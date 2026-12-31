# Bitcoin Wallet KMP Library

[![Maven Central](https://img.shields.io/maven-central/v/io.sourlabs.btc/library.svg?label=Maven%20Central)](https://central.sonatype.com/artifact/io.sourlabs.btc/library)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](https://www.apache.org/licenses/LICENSE-2.0)

A Kotlin Multiplatform library for managing Bitcoin wallets. Provides a high-level API for wallet operations including HD key derivation, address generation, UTXO management, transaction creation, and blockchain synchronization.

Built on top of [ACINQ's bitcoin-kmp](https://github.com/ACINQ/bitcoin-kmp) library.

## Features

- **HD Wallet Support** - BIP32/44/49/84/86 hierarchical deterministic key derivation
- **Multiple Address Types** - Legacy (P2PKH), Nested SegWit (P2SH-P2WPKH), Native SegWit (P2WPKH), and Taproot (P2TR)
- **Watch-Only Wallets** - Create wallets from extended public keys (xpub/ypub/zpub) or output descriptors, including multisig
- **Hardware Wallet Signing** - Build a PSBT, sign it on the device, then verify and broadcast the result
- **UTXO Selection** - Multiple selection strategies (automatic, oldest-first, largest-first, privacy-optimized)
- **Transaction Creation** - Build, sign, and broadcast transactions with RBF support, a random change position, and a lock time against fee sniping
- **Blockchain Sync** - Real-time synchronization via Blockstream, Mempool.space, or custom APIs with automatic fallback
- **Reactive Events** - StateFlow and SharedFlow for wallet state and events
- **Custom Storage** - Pluggable storage interface for persistence

## Supported Platforms

| Platform | Architectures |
|----------|---------------|
| JVM | x64, arm64 |
| Android | API 24+ (arm64-v8a, armeabi-v7a, x86, x86_64) |
| iOS | arm64, x64, simulator |
| Linux | x64, arm64 |

## Installation

Add the dependency to your `build.gradle.kts`:

```kotlin
// For Kotlin Multiplatform projects
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.sourlabs.btc:library:0.7.1")
        }
    }
}

// For single-platform projects (JVM/Android)
dependencies {
    implementation("io.sourlabs.btc:library-jvm:0.7.1")  // JVM
    implementation("io.sourlabs.btc:library-android:0.7.1")  // Android
}
```

Make sure you have Maven Central in your repositories:

```kotlin
repositories {
    mavenCentral()
}
```

## Quick Start

```kotlin
import io.sourlabs.btc.wallet.api.BitcoinKit
import io.sourlabs.btc.wallet.core.WalletConfig
import io.sourlabs.btc.wallet.core.SyncConfig
import io.sourlabs.btc.wallet.keys.SeedManager
import io.sourlabs.btc.wallet.models.Network
import io.sourlabs.btc.wallet.models.Purpose
import kotlinx.coroutines.launch

// 1. Generate a new mnemonic (or use an existing one)
val mnemonic = SeedManager.generateMnemonicCode(SeedManager.MnemonicSize.Max)

// 2. Create wallet configuration
val config = WalletConfig.FromMnemonic(
    mnemonic = mnemonic,
    purpose = Purpose.BIP84,      // Native SegWit (bc1q... addresses)
    network = Network.MAINNET,
    gapLimit = 20
)

// 3. Build the wallet. The builder picks a sensible default sync source for
//    the network (Blockstream for mainnet/testnet/signet, Mempool.space for
//    Testnet4). Override with .syncConfig(...) when you want something else.
val wallet = BitcoinKit.builder(config).build()

// 4. Start the wallet (in a coroutine scope)
coroutineScope.launch {
    wallet.start()

    // Get a receive address
    val address = wallet.receiveAddress()
    println("Send Bitcoin to: $address")

    // Check balance
    val balance = wallet.getBalance()
    println("Balance: ${balance.spendable} satoshis")
}
```

## Wallet Configuration

The library supports multiple ways to initialize a wallet:

### From Mnemonic (BIP39)

```kotlin
val config = WalletConfig.FromMnemonic(
    mnemonic = listOf("abandon", "abandon", ..., "about"),  // 12, 15, 18, 21, or 24 words
    passphrase = "",                    // Optional BIP39 passphrase
    purpose = Purpose.BIP84,            // Address type
    network = Network.MAINNET,
    account = 0,                        // BIP44 account index
    gapLimit = 20,                      // Unused address buffer
    confirmationsThreshold = 1          // Min confirmations for spendable UTXOs
)
```

### From Seed

```kotlin
val config = WalletConfig.FromSeed(
    seed = seedBytes,                   // At least 16 bytes
    purpose = Purpose.BIP84,
    network = Network.MAINNET
)
```

### From Extended Private Key

The key must be at *account* depth — `m/purpose'/coin'/account'`, BIP-32 depth 3
(e.g. `xprv9z…` exported by a hardware wallet for a specific account). Master
xprvs (depth 0) are rejected: deriving the account from a master could silently
produce the wrong wallet, so callers must do that derivation themselves.

The key's prefix must also agree with `network` and `purpose`, or building the wallet
throws `WalletInitializationException`:

| Prefix | `network` | `purpose` |
|--------|-----------|-----------|
| `xprv`, `xpub` | `MAINNET` | any |
| `yprv`, `ypub` | `MAINNET` | `BIP49` |
| `zprv`, `zpub` | `MAINNET` | `BIP84` |
| `tprv`, `tpub` | any other | any |
| `uprv`, `upub` | any other | `BIP49` |
| `vprv`, `vpub` | any other | `BIP84` |

```kotlin
val config = WalletConfig.FromExtendedPrivateKey(
    accountExtendedPrivateKey = "xprv9z...",  // at m/84'/0'/0' for this example
    purpose = Purpose.BIP84,
    network = Network.MAINNET,
    account = 0,
)
```

### Watch-Only Wallet

The key must be at account depth as well — typical hardware-wallet xpub exports
already satisfy this (Coldcard, Ledger, Trezor export at `m/purpose'/coin'/account'`).

The prefix rule in the table above applies here too.

```kotlin
val config = WalletConfig.WatchOnly(
    extendedPublicKey = "zpub6rFR7...",   // account-level zpub or xpub
    purpose = Purpose.BIP84,              // a ypub needs Purpose.BIP49
    network = Network.MAINNET,
    account = 0,
)
```

### From an Output Descriptor

A BIP-380 output descriptor also creates a watch-only wallet. It must end with its
`#checksum`. The purpose and the network come from the descriptor itself: an `xpub` gives
`MAINNET`, and a `tpub` always gives `TESTNET`.

```kotlin
val config = WalletConfig.WatchOnlyDescriptor(
    descriptor = "wpkh([73c5da0a/84h/0h/0h]xpub6CatWdiZiodmUeTDp8LT5or8nmbKNcuyvz7WyksVFkKB4RHwCD3XyuvPEbvqAQY3rAPshWcMLoP2fMFMKHPJ4ZeZXYVUhLv1VMrjPC7PW6V/<0;1>/*)#qf45pmyh"
)
```

| Descriptor | Wallet |
|------------|--------|
| `pkh(KEY)` | `BIP44` |
| `sh(wpkh(KEY))` | `BIP49` |
| `wpkh(KEY)` | `BIP84` |
| `tr(KEY)` | `BIP86`, key path only |
| `wsh(sortedmulti(M, KEY1, ..., KEYN))` | P2WSH multisig, receive and sync only |

The key of a single-key descriptor must be at account depth (BIP-32 depth 3). Multisig keys
can be at any depth, such as the usual BIP-48 keys at `m/48'/0'/0'/2'` (depth 4). The
`[fingerprint/path]` key origin is optional, but
[signing with a hardware wallet](#signing-with-a-hardware-wallet-psbt) needs it.

An import screen must handle two exceptions. Catch `WalletException`, which both extend, to
handle them together, or catch each one to tell the cases apart:

- `WalletConfig.WatchOnlyDescriptor(...)` throws `DescriptorException` for an invalid or
  unsupported descriptor.
- `BitcoinKit.builder(config).build()` throws `WalletInitializationException` when the
  key of a single-key descriptor is not at account depth, for example a master key.

To export a wallet as a descriptor, for example to watch it from another app:

```kotlin
val descriptor = WalletDescriptorExport.outputDescriptor(config)
```

A descriptor holds no private key, but anyone who has it can see every address of the account.

## Address Types (Purpose)

| Purpose | Script Type | Address Format | Description |
|---------|-------------|----------------|-------------|
| `BIP44` | P2PKH | `1...` | Legacy addresses |
| `BIP49` | P2SH-P2WPKH | `3...` | Nested SegWit |
| `BIP84` | P2WPKH | `bc1q...` | Native SegWit v0 |
| `BIP86` | P2TR | `bc1p...` | Taproot (SegWit v1) |

## Networks

| Network | Description |
|---------|-------------|
| `Network.MAINNET` | Bitcoin mainnet |
| `Network.TESTNET` | Bitcoin testnet (Testnet3) |
| `Network.TESTNET4` | Bitcoin Testnet4 (replaces Testnet3; served by Mempool.space, not Blockstream) |
| `Network.SIGNET` | Bitcoin signet |
| `Network.REGTEST` | Local regtest |

## Core Operations

### Address Management

```kotlin
// Get a fresh receive address
val address = wallet.receiveAddress()

// Get all used addresses
val usedAddresses = wallet.usedAddresses()

// Validate an address
val isValid = wallet.validateAddress("bc1q...")

// Parse address details
val info = wallet.parseAddress("bc1q...")
// info?.scriptType, info?.scriptPubKey
```

### Balance

```kotlin
val balance = wallet.getBalance()

println("Spendable: ${balance.spendable} sats")     // Confirmed, meets threshold
println("Unconfirmed: ${balance.unconfirmed} sats") // Pending confirmations
println("Locked: ${balance.locked} sats")           // Time-locked
println("Total: ${balance.total} sats")
```

### Sending Bitcoin

```kotlin
// Get transaction info before sending
val sendInfo = wallet.sendInfo(
    toAddress = "bc1q...",
    amount = 100_000,           // Amount in satoshis
    feeRate = 25                // Fee rate in sat/vB
)
println("Fee: ${sendInfo?.fee} sats")

// Create and broadcast transaction
val result = wallet.send(
    toAddress = "bc1q...",
    amount = 100_000,
    feeRate = 25,
    rbfEnabled = true,                  // Enable Replace-By-Fee
    subtractFeeFromAmount = false       // Deduct fee from amount?
)

result.onSuccess { txId ->
    println("Transaction sent: $txId")
}.onFailure { error ->
    println("Failed: ${error.message}")
}
```

What a failed `send` leaves behind depends on its cause:

- When the network did not take the transaction, nothing changes in the wallet, so you can
  retry it. That is so when the explorer's node rejects it, when the explorer refuses the
  request (for example with a 429), when the device is offline or can't connect, and when no
  sync is running. If the error says `missingorspent`, the stored coins are out of date: call
  `refresh()` before the retry.
- After a timeout, a dropped connection or a 5xx the payment may still go through. The wallet
  then shows it as pending and counts its coins as locked, and a retry would pay a second time
  from other coins. If it never arrived, the next full sync frees its coins, and it becomes
  `INVALID` once the network has a later transaction that spends one of them. To take it out of
  the history before that, see [Removing a Pending Transaction](#removing-a-pending-transaction).

### Creating Transactions Without Broadcasting

`createTransaction` and `createSweepTransaction` record the spend at once, before you
broadcast: the coins leave the balance and the transaction shows as pending. The coins stay
reserved for it, also when `broadcastTransaction` fails. If it never reaches the network,
[remove it](#removing-a-pending-transaction) to bring them back.

```kotlin
// Create a signed transaction without broadcasting
val createdTx = wallet.createTransaction(
    toAddress = "bc1q...",
    amount = 100_000,
    feeRate = 25
)

println("TxId: ${createdTx.txId}")
println("Size: ${createdTx.vSize} vBytes")
println("Fee: ${createdTx.fee} sats (${createdTx.feeRate} sat/vB)")
println("Raw: ${createdTx.rawTx.toHexString()}")

// Broadcast later
val result = wallet.broadcastTransaction(createdTx.rawTx.toHexString())
```

### Sweep All Funds

```kotlin
val sweepTx = wallet.createSweepTransaction(
    toAddress = "bc1q...",
    feeRate = 10
)
wallet.broadcastTransaction(sweepTx.rawTx.toHexString())
```

### Removing a Pending Transaction

A transaction that never reached the network stays pending in `transactions()`. The library
does not remove it by itself: that the explorer does not know a transaction is no proof that
it never arrives. An app can remove it:

```kotlin
try {
    wallet.removePendingTransaction(txId)
    wallet.refresh() // Brings its coins back
} catch (e: TransactionRemovalException.NotPending) {
    println("Not pending: ${e.status}") // null when it is not in the wallet
} catch (e: TransactionRemovalException.KnownToExplorer) {
    println("The network has it, so it can still confirm")
} catch (e: TransactionRemovalException.ExplorerUnavailable) {
    println("The explorer could not be asked or is behind, or no sync is running")
}
```

**Warn the user first.** This does not cancel the payment. Anyone who has the signed transaction
can still broadcast it, until another transaction spends one of its inputs. If it arrives after
all, a later sync adds it again, and a new payment from other coins has then paid twice.

Two limits:

- Only a pending transaction can be removed. One that became `INVALID` reserves no coins, but it
  stays in the history until `clearData()`.
- When another pending transaction spends the same coin, the coin stays reserved until you remove
  that one too. That happens when a full sync freed the coin of a `send` that never arrived, and
  a later transaction took it.

### Signing with a Hardware Wallet (PSBT)

A single-key wallet created from a [descriptor](#from-an-output-descriptor) with a
`[fingerprint/path]` key origin can spend through a hardware wallet. `signOnDevice` stands
for your own transport to the device, such as a QR code, a file or NFC:

```kotlin
// 1. Build the unsigned PSBT. This changes no wallet state.
val draft = wallet.buildPsbt(
    toAddress = "bc1q...",
    amount = 100_000,
    feeRate = 25
)
println("Sends ${draft.amount} sats, fee ${draft.fee} sats")

// 2. Sign it on the device
val signedPsbt = signOnDevice(draft.base64)

// 3. Check the result against the draft, then broadcast it
try {
    val signed = wallet.finalizeSigned(draft, signedPsbt)
    wallet.broadcastSigned(signed)
        .onSuccess { txId -> println("Transaction sent: $txId") }
        .onFailure { error -> println("Failed: ${error.message}") }
} catch (e: PsbtException) {
    println("Refused: ${e.message}")
}
```

- Keep `draft` until the device answers: it cannot be rebuilt from the base64 text.
- `finalizeSigned` takes a PSBT, finalized or not, or a raw transaction, as text or as a
  `ByteArray`. It throws a `PsbtException` unless the result is exactly the drafted
  transaction with valid signatures over all of it.
- `buildPsbt` throws a `PsbtException` too, for example for a multisig wallet or a wallet
  with no key origin.
- `broadcastSigned` needs a running sync, and so does `buildPsbt` when it must fetch a parent
  transaction. A wallet that is stopped, or was started with `SyncMode.OneShot`, has none.
- A failed `broadcastSigned` leaves the same behind as a failed [`send`](#sending-bitcoin).

### UTXO Selection Strategies

```kotlin
import io.sourlabs.btc.wallet.utxo.SelectionStrategy

wallet.send(
    toAddress = "bc1q...",
    amount = 100_000,
    feeRate = 25,
    strategy = SelectionStrategy.AUTOMATIC       // Default: optimize for fees + privacy
    // strategy = SelectionStrategy.OLDEST_FIRST   // FIFO selection
    // strategy = SelectionStrategy.LARGEST_FIRST  // Minimize number of inputs
    // strategy = SelectionStrategy.SMALLEST_FIRST // Consolidate small UTXOs
    // strategy = SelectionStrategy.PRIVACY_OPTIMIZED // Avoid linking UTXOs
)
```

### Transaction History

```kotlin
// Get all transactions
val transactions = wallet.transactions()

// Filter by type
val incoming = wallet.transactions(type = TransactionType.INCOMING)
val outgoing = wallet.transactions(type = TransactionType.OUTGOING)

// Limit results
val recent = wallet.transactions(limit = 10)

// Get specific transaction
val tx = wallet.getTransaction("txid...")
tx?.let {
    println("Amount: ${it.amount} sats")
    println("Fee: ${it.fee} sats")
    println("Status: ${it.status}")  // PENDING, RELAYED, CONFIRMED, INVALID
    println("Confirmations: ${it.confirmations(currentBlockHeight)}")
}
```

### Fee Estimation

```kotlin
val fees = wallet.getRecommendedFees()
fees?.let {
    println("Fastest (next block): ${it.fastestFee} sat/vB")
    println("Half hour: ${it.halfHourFee} sat/vB")
    println("Hour: ${it.hourFee} sat/vB")
    println("Economy: ${it.economyFee} sat/vB")
    println("Minimum: ${it.minimumFee} sat/vB")
}
```

### Maximum Spendable Amount

```kotlin
// Calculate max amount you can send at a given fee rate
val maxAmount = wallet.maximumSpendableValue(feeRate = 25)
println("Maximum spendable: $maxAmount sats")
```

## Event Handling

The wallet emits reactive events through Kotlin Flows:

```kotlin
// Observe sync state
wallet.syncState.collect { state ->
    when (state) {
        is SyncState.NotSynced -> println("Not synced")
        is SyncState.Syncing -> println("Syncing: ${(state.progress * 100).toInt()}%")
        is SyncState.Synced -> {
            // Above 0 when some addresses could not be read: the balance may miss funds.
            println("Synced at ${state.lastSyncTime}, ${state.failedAddresses} addresses failed")
        }
        is SyncState.Error -> println("Sync error: ${state.message}")
    }
}

// Observe wallet events
wallet.events.collect { event ->
    when (event) {
        is WalletEvent.BalanceUpdated ->
            println("New balance: ${event.balance.total}")
        is WalletEvent.TransactionReceived ->
            println("Received: ${event.transaction.amount} sats")
        is WalletEvent.TransactionCorrected ->
            // Replaces what you stored or showed for the same txId.
            println("Corrected ${event.transaction.txId}: ${event.transaction.amount} sats")
        is WalletEvent.TransactionSent ->
            println("Sent: ${event.transaction.txId}")
        is WalletEvent.TransactionStatusChanged ->
            println("Tx ${event.txId}: ${event.oldStatus} -> ${event.newStatus}")
        is WalletEvent.NewBlock ->
            println("New block: ${event.height}")
        is WalletEvent.WalletError ->
            println("Error: ${event.message}")
        is WalletEvent.SyncStateChanged -> { /* handled by syncState flow */ }
    }
}
```

A slow collector can miss events: the stream drops the oldest ones when its buffer is full. If your app keeps its own copy of the history, read `transactions()` again each time that `syncState` becomes `Synced`.

## Custom Storage

By default, the library uses in-memory storage. For persistence, implement the `WalletStorage` interface:

```kotlin
class MyDatabaseStorage : WalletStorage {
    override val publicKeyStorage: PublicKeyStorage = MyPublicKeyStorage()
    override val transactionStorage: TransactionStorage = MyTransactionStorage()
    override val unspentOutputStorage: UnspentOutputStorage = MyUnspentOutputStorage()
    override val blockInfoStorage: BlockInfoStorage = MyBlockInfoStorage()

    override suspend fun clearAll() {
        // Clear all storage
    }
}

// Use custom storage
val wallet = BitcoinKit.builder(config)
    .storage(MyDatabaseStorage())
    .build()
```

## Sync Configuration

```kotlin
// Blockstream (mainnet / testnet / signet)
val syncConfig = SyncConfig.BlockStream.forNetwork(Network.MAINNET)

// Mempool.space (mainnet / testnet / testnet4 / signet)
val syncConfig = SyncConfig.MempoolSpace.forNetwork(Network.TESTNET4)

// Custom BlockStream instance
val syncConfig = SyncConfig.BlockStream(
    baseUrl = "https://my-blockstream-instance.com/api",
    pollingIntervalMs = 30_000
)

// Custom API endpoint (regtest, self-hosted Esplora, etc.)
val syncConfig = SyncConfig.CustomApi(
    baseUrl = "https://my-api.com",
    pollingIntervalMs = 60_000
)

// Smart default per network — what BitcoinKit.builder uses when no
// .syncConfig() is supplied.
val syncConfig = SyncConfig.defaultForNetwork(Network.TESTNET4)
```

### Blockstream Explorer Enterprise (paid tier)

For higher rate limits, use the authenticated Enterprise endpoints. The library performs the
OAuth2 `client_credentials` exchange, attaches the `Authorization: Bearer <token>` header to
every request, and transparently re-fetches the token on 401 (tokens live for ~5 minutes and
no refresh token is issued).

```kotlin
val syncConfig = SyncConfig.BlockStream.enterprise(
    network = Network.MAINNET,
    clientId = clientId,
    clientSecret = clientSecret
)
```

Enterprise only serves mainnet and testnet:
 - `SIGNET` falls back to Blockstream's free public Signet endpoint (no auth).
 - `REGTEST` and `TESTNET4` throw `IllegalArgumentException` — Blockstream has
   no endpoint for either. For Testnet4 use `SyncConfig.MempoolSpace.forNetwork(Network.TESTNET4)`;
   for regtest construct `SyncConfig.BlockStream(baseUrl = ...)` or
   `SyncConfig.CustomApi(...)` explicitly.

> **Never ship `clientSecret` inside a distributed client binary.** A secret bundled into an
> Android APK, iOS IPA, or desktop build is not secret — anyone who downloads the binary can
> extract it. For production apps with untrusted clients, run a small backend you control
> that holds the secret and proxies Explorer API requests (or mints short-lived tokens for
> your clients). For local development or trusted server-side use, load the credentials from
> environment variables, platform keystores, or a secrets manager — never commit them.

### Fallback Sync Providers

You can configure fallback sync providers that are automatically tried if the primary provider fails or times out:

```kotlin
val wallet = BitcoinKit.builder(config)
    .syncConfig(SyncConfig.BlockStream.forNetwork(Network.MAINNET))
    .addFallbackSyncConfig(SyncConfig.MempoolSpace.forNetwork(Network.MAINNET))
    .addFallbackSyncConfig(SyncConfig.CustomApi("https://my-node.example.com/api"))
    .build()
```

When sync starts, the library tries each provider in order. If the primary (BlockStream in this example) fails, it automatically falls back to MempoolSpace, then to the custom API. A provider that fails on every address counts as failed. Fallback attempts are reported as `WalletEvent.WalletError` events so you can observe them via the `events` flow, and so is a sync that missed some addresses.

### Sync Efficiency

The library minimizes calls to the Blockchain Explorer in a few ways:

- **Single-call block-tip lookup.** A full sync fetches tip metadata (height, hash, timestamp) via a single `GET /blocks` call, instead of the three round-trips (`/blocks/tip/height`, `/block-height/{h}`, `/block/{hash}`) that a naive Esplora client would make.
- **Per-address probing.** For each address in the gap-limit pool, a cheap `GET /address/{addr}` call reads the current confirmed and mempool tx counts. The expensive per-address calls (`/txs`, `/utxo`) only fire when those counts have actually changed since the last sync.
- **Delta tx fetching.** When new confirmed transactions are detected, the library paginates `GET /address/{addr}/txs/chain` and stops as soon as it sees the last-known txid — so subsequent syncs of an active address only fetch the new transactions, not the full history.
- **One call per idle poll.** A poll asks for the tip hash first. While it is the stored one, only unconfirmed transactions are checked, and the addresses that the last sync could not read are read again, after one `/blocks` call. When it changed, the poll fetches `/blocks` once and the full sync uses that answer. After a chain reorg, the sync also reads the transactions of the last 10 blocks and the coins of each used address again.
- **Cached block height.** `getCurrentBlockHeight()` returns the tip cached by the sync loop in local storage, falling back to the network only before the first sync completes.

With the default gap limit of 20, a full sync of a fresh wallet costs 41 calls: one block-tip call plus one probe per address. A used wallet has more addresses to probe, because the pool holds 20 unused addresses after the last used one on each chain. The full per-address fetch only fires when an address has actually changed.

## Trust and Privacy

The library is a light client of the Esplora or Mempool.space server in your `SyncConfig`.
By default that is a public server of a third party: Blockstream, or Mempool.space for Testnet4.

- **The server is trusted.** Balances, history and confirmations are what it reports. The
  library does not check them against block headers or merkle proofs (no SPV), so a dishonest
  or faulty server can hide a payment or report one that does not exist.
- **The server sees your addresses.** A sync sends it every address of the wallet, change and
  unused ones included, so it can link them to each other and to your IP address. Each
  fallback provider that is used sees them too, and `BitcoinKit.scanWallet` sends the
  addresses of all four purposes.
- **The server never gets your keys.** Keys are derived and transactions are signed locally. Of
  your wallet, it receives only addresses, transaction IDs and signed transactions.

To depend on no third party, run your own Esplora server on your own node, and set it with
`SyncConfig.CustomApi`. Add no public fallback provider, and pass the same config to
`BitcoinKit.scanWallet` as `syncConfig`.

## Wallet Scanning

Scan for existing wallet activity before creating a wallet:

```kotlin
val scanResult = BitcoinKit.scanWallet(
    mnemonic = mnemonic,
    passphrase = "",
    network = Network.MAINNET
)

// scanResult contains detected address types and balances.
// Throws IllegalArgumentException if the mnemonic is not valid, and
// ScanException if the explorer keeps failing.
```

## Lifecycle Management

```kotlin
// Start wallet (initializes keys, starts sync). Suspends until the first
// sync attempt has finished — syncState is Synced or Error by the time
// start() returns. So you can immediately use getBalance() / transactions()
// / receiveAddress() without observing syncState yourself.
wallet.start()

// Manual refresh
wallet.refresh()

// Stop sync operations. Suspends until the sync coroutine has actually
// exited, so subsequent state mutations (clearData) don't race.
wallet.stop()

// Clear all wallet data
wallet.clearData()
```

## Error Handling

The library throws specific exceptions:

```kotlin
try {
    wallet.send(...)
} catch (e: InvalidAddressException) {
    // Invalid destination address
} catch (e: InvalidAmountException) {
    // Amount is non-positive, below the destination's dust threshold,
    // or feeRate is below 1 sat/vB
} catch (e: InsufficientFundsException) {
    // Not enough balance
} catch (e: SigningException) {
    // Watch-only wallet or signing failed
} catch (e: BroadcastException) {
    // Network broadcast failed
} catch (e: ScanException) {
    // Wallet restoration scan aborted: an address kept failing after retries
    // (only thrown by BitcoinKit.scanWallet / MultiPurposeScanner)
} catch (e: WalletException) {
    // General wallet error
}
```

## Logging

The library logs through [Kermit](https://github.com/touchlab/Kermit) with one
tag per major component, so consumers can filter or suppress per-component:

| Tag | Source |
|-----|--------|
| `BitcoinKit` | `BitcoinKit` (start/stop/send/scan entry points) |
| `SyncManager` | `SyncManager` (sync lifecycle, polling, fallback decisions) |
| `BlockchainExplorerApi` | `BlockchainExplorerApi` (HTTP, retry, auth) |
| `MultiPurposeScanner` | `MultiPurposeScanner` (per-purpose chain walks during restoration) |

Raise the global minimum severity to quiet things down:

```kotlin
co.touchlab.kermit.Logger.setMinSeverity(co.touchlab.kermit.Severity.Warn)
```

See [Kermit's docs](https://kermit.touchlab.co/) for per-tag filtering and custom
log writers if you need finer control.

## API Reference

### BitcoinKit

The main facade class. Key properties and methods:

| Property/Method | Description |
|----------------|-------------|
| `network` | Current network (MAINNET, TESTNET, etc.) |
| `purpose` | Address type (BIP44, BIP49, BIP84, BIP86) |
| `isWatchOnly` | Whether wallet can sign transactions |
| `syncState` | StateFlow of sync state |
| `events` | SharedFlow of wallet events |
| `start()` | Initialize and start syncing. Suspends until first sync finishes (Synced or Error). |
| `stop()` | Stop sync operations. Suspends until the sync coroutine has actually exited. |
| `refresh()` | Manually trigger sync |
| `receiveAddress()` | Get fresh receive address |
| `getBalance()` | Get current balance |
| `send()` | Create, sign, and broadcast transaction |
| `createTransaction()` | Create signed transaction without broadcast |
| `buildPsbt()` | Build an unsigned PSBT for a hardware wallet |
| `finalizeSigned()` | Check what the hardware wallet signed against the draft |
| `broadcastSigned()` | Broadcast a transaction from `finalizeSigned()` |
| `transactions()` | Get transaction history |
| `removePendingTransaction()` | Remove a pending transaction that the explorer does not know |
| `getRecommendedFees()` | Get fee estimates |

### Static Methods

```kotlin
SeedManager.generateMnemonicCode()           // Generate new mnemonic (24 words)
with(SeedManager) { mnemonic.validate() }    // Validate mnemonic words
BitcoinKit.scanWallet(mnemonic, ...)         // Scan for existing activity
```

## Dependencies

Current versions are tracked in [`gradle/libs.versions.toml`](gradle/libs.versions.toml).

| Library | Purpose |
|---------|---------|
| [bitcoin-kmp](https://github.com/ACINQ/bitcoin-kmp) | Core Bitcoin implementation |
| [secp256k1-kmp](https://github.com/ACINQ/secp256k1-kmp) | Elliptic curve cryptography |
| [Ktor](https://ktor.io) | HTTP networking |
| [kotlinx-coroutines](https://github.com/Kotlin/kotlinx.coroutines) | Async/await and Flows |
| [kotlinx-serialization](https://github.com/Kotlin/kotlinx.serialization) | JSON serialization |
| [Kermit](https://github.com/touchlab/Kermit) | Multiplatform logging |

## Building from Source

```bash
# Build all targets
./gradlew build

# Run tests
./gradlew allTests

# Platform-specific tests
./gradlew jvmTest
./gradlew iosSimulatorArm64Test
./gradlew linuxX64Test

# Publish to Maven Local
./gradlew publishToMavenLocal
```

## Contributing

Contributions are welcome — see [CONTRIBUTING.md](CONTRIBUTING.md) for setup,
the PR workflow, and code conventions.

## Security

To report a vulnerability, please follow the process in [SECURITY.md](SECURITY.md).
Do not open a public issue for security-sensitive bugs.

## Code of Conduct

This project follows the [Contributor Covenant](CODE_OF_CONDUCT.md). By
participating, you agree to abide by its terms.

## License

```
Copyright 2026 Sour Labs

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```
