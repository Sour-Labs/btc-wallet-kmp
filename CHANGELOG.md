# Changelog

All notable changes to this library are documented here. The format is based on
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project
adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

Until `1.0.0`, treat every `0.x → 0.y` bump as potentially breaking.

## [Unreleased]

### Added

- `BitcoinKit.removePendingTransaction(txId)` removes a pending transaction that never reached
  the network, and the next full sync brings its coins back. It used to stay in
  `transactions()` until `clearData()`. The call throws a `TransactionRemovalException` and
  removes nothing when the transaction is not pending, when the explorer knows it, or when the
  explorer can't be asked or does not have the last synced block. It does not cancel the payment:
  the signed transaction can still be broadcast until another one spends one of its inputs, so
  warn the user before you offer it. An `INVALID` transaction can't be removed, and a coin that
  another pending transaction spends too stays reserved until that one is also removed.

### Changed

- **Breaking: some saved wallets no longer open.** `BitcoinKit.builder(config).build()`
  now throws `WalletInitializationException` for a `WalletConfig.FromExtendedPrivateKey`
  or `WalletConfig.WatchOnly` whose key prefix contradicts `network` (e.g. a `tpub`
  with `MAINNET`, or an `xpub` with `TESTNET`) or `purpose` (e.g. a `zpub` with
  `BIP44`). The prefix used to be ignored, so the wallet derived addresses for a
  network or script type that the key was not exported for. `xpub`, `xprv`, `tpub` and
  `tprv` stay valid for every purpose.

  The same check runs in every call that takes such a config or key, not only in
  `build()`:
  - `WalletDescriptorExport.outputDescriptor(config)`
  - `HDWalletManager.fromConfig`, `fromExtendedPrivateKey` and `fromExtendedPublicKey`
  - `HDWalletManager.fromDescriptor` and `fromOutputDescriptor`, for a `Descriptor` or
    `MultisigDescriptor` built by hand whose `network` contradicts a key's prefix, e.g.
    `Descriptor.Wpkh(null, xpub, Network.REGTEST)`. The purpose is not compared here.
    A parsed descriptor string takes its network from the prefix, so it always agrees.

  **For new deposits, create the wallet again** with the `purpose` and `network` that
  the key was exported for (e.g. `BIP49` for a `ypub`) and with new storage. The old
  wallet's addresses are ones that the key's own wallet, such as a hardware wallet,
  does not show or scan.

  Coins received at the old addresses are not lost. To reach them and move them, open
  the old wallet once more: keep `network`, `purpose` and `account` as they were saved
  and re-encode the key with the neutral prefix of that network. Do not use this as a
  migration of the saved key: a neutral prefix fits every purpose, so the library can
  no longer detect the mismatch, and the wallet keeps giving out the old addresses.

  ```kotlin
  val testnet = network != Network.MAINNET
  // WatchOnly: gives an xpub or a tpub
  DeterministicWallet.ExtendedPublicKey.decode(savedKey).second.encode(testnet)
  // FromExtendedPrivateKey: gives an xprv or a tprv
  DeterministicWallet.ExtendedPrivateKey.decode(savedKey).second.encode(testnet)
  ```

- **Breaking: an invalid extended key throws another exception type.** The calls above
  now throw `WalletInitializationException` for a key that cannot be decoded (bad
  checksum, unsupported prefix such as `Zpub`, private key in place of a public one).
  They used to let bitcoin-kmp's `IllegalArgumentException` through, and
  `WalletInitializationException` is not a subclass of it. An app that catches
  `IllegalArgumentException` to report a mistyped key must now catch
  `WalletInitializationException`. The new message does not quote the key.
  An invalid key in a descriptor string throws `DescriptorException` (see Security).
- **Breaking: `HDWalletManager.fromOutputDescriptor` decodes every cosigner key of a
  `MultisigDescriptor` built by hand.** For an invalid key after the first one it now
  throws `WalletInitializationException`. Such a key used to fail later, when the first
  address was derived.
- **Breaking for a custom `WalletStorage`: `TransactionStorage` has a new method,
  `revertConfirmation(txId)`.** It must set the status to `RELAYED`, clear the block height
  and the timestamp, and set `lostBlock`, a new property of `WalletTransaction` that the
  storage must keep. The sync calls it when a chain reorg removed the block of a transaction
  (see Fixed). The hash of the stored `BlockInfo` can now be empty: the last sync then used
  an explorer whose chain ended below that block.
- **Breaking for a custom `WalletStorage`: `TransactionStorage` has a new method,
  `updateImpact(txId, type, amount, fee)`.** It must set these three values of the stored
  transaction, and leave the others as they are. The sync calls it to correct a
  transaction that was stored before the wallet knew all of its keys (see Fixed).
- **Breaking for a custom `WalletStorage`: `PublicKeyStorage` has a new method,
  `markAsUnused(path)`.** It must undo `markAsUsed` for the key, and leave its other values as
  they are. `removePendingTransaction` calls it, so that the change address of the removed
  transaction can be used again (see Added).
- **Breaking for a `when` over `WalletEvent` with no `else`: there is a new event,
  `TransactionCorrected(transaction)`.** The sync emits it after each such correction. An app
  that keeps or shows the amounts from `TransactionReceived` must replace them with these.
  A slow collector can miss events, so an app that keeps its own copy must also read
  `transactions()` again each time that `syncState` becomes `Synced`.
- A poll now asks for `/blocks/tip/hash`, and for `/blocks` only when the hash changed. A
  `SyncConfig.CustomApi` server must serve it, as Esplora and mempool.space do. It should
  serve `/block-height/{height}` too: without it, a sync after more than 10 blocks reads the
  recent transactions and the coins of each used address again.
- `BitcoinKit.send` and `broadcastSigned` now undo the record of the spend when the network
  did not take the transaction, and keep it when that is not clear (see Fixed).
  `createTransaction` and `createSweepTransaction` still record the spend at once, for a
  caller that broadcasts with `broadcastTransaction`. A rejection there does not undo the
  record: the coins stay reserved, and the pending entry stays, until
  `removePendingTransaction` or `clearData()`.
- A full sync now emits `TransactionStatusChanged` for each stored transaction whose status
  it changes, also when a new block confirms one. Only a poll without a new block did.
- A pending transaction now becomes `RELAYED` when a sync sees that the explorer knows it.
  Until then, a full sync does not bring back the coins that it spends, also when the
  explorer still lists them.
- A pending transaction now becomes `INVALID` when the network has another transaction that
  spends one of its coins, such as a later `send` after one that never arrived. It then no
  longer reserves its coins. A relayed transaction becomes `INVALID` when the other one is in
  a block. An unconfirmed transaction that spends an output of an invalid one becomes `INVALID`
  too, and the outputs of an invalid one leave the balance. If a full sync finds the
  transaction on the network after all, it becomes `RELAYED` or `CONFIRMED`.
- `send`, `broadcastSigned`, `broadcastTransaction`, the two create calls,
  `removePendingTransaction` and `clearData()` now wait for each other, so each of them can take
  as long as a broadcast that is running.
- `send` and `broadcastSigned` now succeed when the explorer answers that the network has
  the transaction already.
- Coin selection now decides between equal coins by their id, not by the order in which the
  storage returns them, so a retry selects the same coins.
- The change output is now before or after the destination at random, so its position no
  longer shows which output is change. It used to be always second. Code that reads the
  destination as output 0 must find it by its script. For an `UnsignedTransaction`,
  `changeOutputIndex` gives the position of the change. An `OP_RETURN` output stays last.
- New transactions, sweeps and PSBTs now have the height of the last synced chain tip as
  their lock time, as in Bitcoin Core, against fee sniping. It used to be 0, which also
  helped to identify the wallet. When the explorer is behind that tip, its own lower height is
  used, because its node would reject a higher one. It stays 0 when no tip is known, or when
  the tip is more than 8 hours old. `TransactionBuilder` itself still uses 0 by default, and
  `buildSweep` has a new `lockTime` parameter.

### Security

- `toString()` of every `WalletConfig` now prints `***` for the mnemonic, passphrase,
  seed, extended key or descriptor, so a config in a log line or a string template
  does not show them. This covers `toString()` only: the properties still hold the
  secrets, so do not pass a config to a serializer that reads its properties.
- Errors for a malformed descriptor, extended key or mnemonic no longer quote the
  input, which can be a secret that the user pasted. A malformed extended key now
  throws `WalletInitializationException`, in place of bitcoin-kmp's own exception.
- The descriptor parsers now decode every key, so a malformed key in a descriptor throws
  `DescriptorException.Malformed` at parse time, also for the later keys of a multisig
  descriptor, which failed only when the wallet derived its first address.

### Fixed

- A `wsh(sortedmulti(...))` descriptor whose first key is not at account depth now opens,
  such as the usual BIP-48 export with keys at `m/48'/0'/0'/2'`. `build()` used to throw
  `WalletInitializationException` for it, but accepted the same key in a later position.
  Single-key wallets still need a key at account depth.
- A chain reorg no longer leaves wrong data in the history. The sync now compares the hash
  of the stored tip with the explorer's chain, also when the height did not change. After a
  reorg, it reads the recent transactions and the coins of each used address again, and asks
  for each transaction in the last 10 blocks of the old chain that no address lists any more.
  A transaction that is no longer in a block becomes `RELAYED`, or `INVALID` when the explorer
  no longer knows it, with no height or timestamp, and `TransactionStatusChanged` is emitted.
  One that moved to another block gets its new height. It used to stay `CONFIRMED` at the old
  height for good. A lower tip is not taken for a reorg, because one server of an explorer can
  lag behind another: the stored tip stays, and the recent transactions are checked once the
  explorer reaches it. An answer from a server that is still on the old chain is not stored, and
  a failed request alone reverts nothing without a reorg. A deeper reorg is not fully
  repaired: that needs `clearData()` and `start()`.
- A `BitcoinKit.send` that the network did not take no longer removes the coins from the
  balance or leaves a pending transaction. A retry can use the same coins. This covers a
  rejection by the explorer's node, an explorer that did not handle the request (a 307, 308,
  401, 403, 404, 405 or 429, or a failed request for an access token), a device that is
  offline or can't connect, and a kit with no active sync. On Linux, a refused connection
  still counts as not clear.
- When the outcome is not clear (a timeout, a dropped connection, a 5xx, another 3xx or 4xx, a
  cancellation during the broadcast), `send` still records a pending transaction, and locks
  the coins, so that they are not spent again. They count in `BalanceInfo.locked`, no longer
  as gone. `broadcastSigned` now does so too: it used to record nothing.
- A full sync now frees the coins of such a send if the explorer still lists them. It
  used to skip their addresses, because nothing had changed on the explorer, so the balance
  stayed too low. `PublicKeyStorage.updateSyncState` now gets a `mempoolTxCount` of -1 for
  the addresses that a send spends from, which a custom storage must keep. Coins that an earlier
  version hid need a `clearData()` and `start()`.
- A full sync that runs during a spend no longer stores what it read about the spent
  address before the spend. It reads that address again.
- One full sync now finds every address of a restored wallet that is within the gap
  limit. It also scans the keys that it derives when a used address extends the gap,
  and repeats until no new keys appear (at most 50 passes; the next poll or full sync
  scans what is left). These keys used to wait for the next full sync, so the balance could
  read too low and the receive address could be one that was used before.
- The gap limit is now counted from the last used address, as in BIP-44 and as
  `BitcoinKit.scanWallet` does. Unused addresses before it used to count too, so a
  wallet that had skipped addresses could miss coins for good. An existing wallet
  derives the missing keys when it starts, and its next full sync scans them.
- A restore now stores each transaction with the correct type, amount and fee. A full
  sync first finds all the used addresses, and only then reads their transactions. It
  used to store a transaction before it had derived all the keys in it, so a payment
  could keep its change counted as spent, or a spend could show as incoming.
  When a failed request hides a used address, a transaction can still be stored wrong. The
  later poll or full sync that finds the missing key now corrects its type, amount and fee,
  and emits `TransactionCorrected`, not a second `TransactionReceived`. A sync corrects nothing
  when it can still miss a used address, because of a failed request or an explorer that is
  behind the stored tip: the next full sync that finds them all does.
  Transactions that an earlier version stored wrong stay as they are, unless a sync reads
  them again. To correct them all, call `clearData()` and then `start()`, which reads the
  whole history again.
- A payment to the same key under another script type, such as from a `BIP44` wallet to
  the `BIP84` wallet of the same extended key, now counts as spent. The sync used to
  count it as the wallet's own output and show only the fee. Rows that are already
  stored need the same `clearData()` and `start()`.
- `BitcoinKit.scanWallet` now validates the mnemonic and throws
  `IllegalArgumentException` when it is not a valid English BIP-39 mnemonic. A
  mistyped seed phrase used to scan as an empty wallet.
- `MultiPurposeScanner` no longer counts a failed probe as an empty address, which
  could end the gap-limit walk early and miss funds. It now probes the same address
  again, with backoff, and throws `ScanException` after `maxConsecutiveFailures`
  failures in a row on that address.
- A full sync that could not update some addresses no longer ends in a clean
  `SyncState.Synced`. The new `Synced.failedAddresses` gives the count, from a new
  `SyncState.Warning` in `warnings`, so an app can tell that the balance may miss funds.
  A `WalletEvent.WalletError` reports it too. The warning stays until every address is
  read. It also stays after a restart: `PublicKeyStorage.updateSyncState` gets a
  `chainTxCount` of -1 for an address that is not read yet, which a custom storage must keep.
- After such a sync, each poll now reads only the missing addresses again, also when there
  is no new block, and clears the warning when it has read them all. They used to wait for
  the next block or a `refresh()`, so the balance could stay too low for that time. The
  state stays `Synced` meanwhile, and a poll that reads one emits `BalanceUpdated`.
- A full sync in which every address failed now counts as a failure. At a start it moves
  on to the next fallback configuration, or ends in `SyncState.Error`.
- `failedAddresses` also counts the addresses that a cancelled full sync at a new block
  did not finish, the new addresses that a full sync leaves unread after 50
  passes, and every address on a start in `IncrementalOnly` with no earlier sync.
- A `refresh()` whose caller is cancelled no longer leaves the state at `Syncing`.
- `Synced.usedFallback` stays true for as long as the fallback is in use. A poll or a
  `refresh()` used to reset it. Warnings about addresses do not set it.
- A `refresh()` now waits for a start sync or a poll that is running, and `stop()` ends a
  `refresh()` that runs or waits.

## [0.7.1] - 2026-09-28

### Changed

- A send with `subtractFeeFromAmount` now keeps change from its script type's dust
  limit up to 546 sats (294 to 546 for P2WPKH, 330 to 546 for P2TR, 540 to 546 for
  P2SH-P2WPKH, exactly 546 for P2PKH), which it used to give to the miner. When the fee for that change
  output leaves the destination below its dust limit, the send now fails with
  `InvalidAmountException`, as in Bitcoin Core. For example, 1,500 sats from a
  1,900-sat P2WPKH coin at 10 sat/vB used to send 390 sats and now fails.

### Fixed

- `BitcoinKit.getRecommendedFees()` on Esplora backends (Blockstream, self-hosted
  electrs through `SyncConfig.CustomApi`). It only asked for mempool.space's
  `/v1/fees/recommended`, which Esplora answers with 404, so it always returned null.
  It now also reads Esplora's `/fee-estimates`: a `SyncConfig.BlockStream` asks that
  first, other configs ask `/v1/fees/recommended` first, and on a 404 either one
  switches to the other endpoint and keeps using it once it answers. The 1, 3, 6 and 144
  block targets map to `fastestFee`, `halfHourFee`, `hourFee` and `economyFee`. Rates
  are rounded up to whole sat/vB (after rounding to sat/kvB, so floating-point noise
  adds nothing), never below 1 sat/vB, and, as on mempool.space, a faster tier is raised
  to any slower tier that quotes more. Esplora has no mempool minimum fee, so
  `minimumFee` is the 1 sat/vB relay floor.
- Change below 546 sats is no longer given to the miner when the change output's
  script type has a lower dust limit. `UnspentOutputSelector` now defaults its
  `dustThreshold` to Bitcoin Core's relay dust limit for the wallet's script type
  (294 sats for P2WPKH, 330 for P2TR, 540 for P2SH-P2WPKH, 546 for P2PKH), and keeps
  change equal to the limit (Core's `IsDust` is `value < limit`). This is the floor
  of Core's wallet rule: Core computes the limit at its discard fee rate, which is
  its longest-horizon fee estimate kept between 3 and 10 sat/vB, or 10 sat/vB when
  it has no estimate. At 10 sat/vB Core drops P2WPKH change below 980 sats. The
  library has no such estimate and uses 3 sat/vB. This affects every call that
  selects coins: `sendInfo`, `createTransaction`, `send`, `buildPsbt` and
  `TransactionCreator.createWithUtxos`. For example, a P2WPKH send of 600 sats from
  coins of 600 and 684 sats at 1 sat/vB now pays a 210-sat fee and returns 474 sats
  of change, where it used to pay 684.

## [0.7.0] - 2026-09-27

### Added

- Hardware-wallet signing through PSBTs (BIP-174, version 0) for single-key
  watch-only wallets built from a descriptor with a `[fingerprint/path]` key
  origin:
  - `BitcoinKit.buildPsbt(toAddress, amount, feeRate, subtractFeeFromAmount)`
    returns a `PsbtDraft`: the unsigned PSBT in base64, the amount and the fee.
    Coins are selected as for a signed send, with RBF. Every input and the
    change output carry a BIP-32 derivation, segwit v0 and legacy inputs carry
    their parent transaction (from local storage, else the explorer), and
    taproot inputs carry their internal key. Building changes no wallet state.
  - `BitcoinKit.finalizeSigned(draft, signed)` takes what the signer returns
    (a PSBT, finalized or not, or a raw transaction; binary, base64 or hex) and
    returns a `SignedTransaction` only if it is exactly the drafted
    transaction, every script verifies against the draft's UTXOs, and every
    signature is SIGHASH_ALL (DEFAULT for taproot).
  - `BitcoinKit.broadcastSigned(signed)` broadcasts it and, once the explorer
    accepts it, records the spend as a signed send does.
  - `PsbtException`, with `MissingKeyOrigin`, `KeyOriginMismatch`,
    `MultisigNotSupported`, `ParentTransactionUnavailable`,
    `ParentTransactionMismatch`, `OtherWallet`, `UnrecognizedSignedData`,
    `SignedTransactionMismatch` and `SignatureInvalid`.
  - `SyncManager.getRawTransaction(txId)` and `UnsignedTransaction.changeKey`.
- `BitcoinKit.sendInfo` takes `subtractFeeFromAmount`, so its quote matches
  what `createTransaction` builds.

### Changed

- Every transaction the wallet signs is checked with the script interpreter
  (`Transaction.correctlySpends`, standard flags) against the outputs it spends
  before it is recorded. A failure throws `SigningException` and leaves the
  wallet's UTXOs, keys and history untouched.
- A subtract-fee send whose destination amount, after the fee, is below the
  dust threshold now fails with `InvalidAmountException` instead of building a
  transaction the network rejects.

### Fixed

- Taproot (BIP-86) spends were signed with a doubly tweaked key, so the network
  rejected every one with "invalid Schnorr signature".
- Subtract-fee sends without change paid about twice the intended fee, and an
  amount at or below the fee signed a negative output whose failed send still
  deleted its UTXOs. Now destination + change + fee equals the inputs, and the
  reported fee equals the fee on chain.
- Sending the exact balance with subtract-fee failed with
  `InsufficientFundsException`.

### Security

- A test now fails CI if key generation stops using the platform's CSPRNG
  (`SecureRandom`, `SecRandomCopyBytes`, `/dev/urandom`).

## [0.6.1] - 2026-06-09

### Added

- `BitcoinKit.firstReceiveAddress()` returns the wallet's first receive address
  (external index 0) as a stable identifier that never advances as addresses are
  used — unlike `receiveAddress()`, which returns the next unused key. Backed by
  a new `PublicKeyManager.externalKeyAt(index)`, which returns the stored key for
  that index when present and otherwise derives it directly, so it resolves
  correctly even on a non-started kit with an empty key pool.

## [0.6.0] - 2026-06-07

### Added

- `WalletDescriptorExport.outputDescriptor(config)` builds a canonical BIP-380
  output descriptor (with checksum) that captures a wallet as watch-only, for
  re-import into another wallet or app. Mnemonic/seed wallets get a full
  `[masterFingerprint/purpose'/coin'/account']` key origin; bare-xpub
  watch-only wallets get an origin-less descriptor; descriptor-backed
  (including `wsh(sortedmulti)` multisig) wallets are returned verbatim. Covers
  both the receive and change branches via the BIP-389 multipath `<0;1>`
  suffix, with the wrapper following the BIP purpose (`pkh` / `sh(wpkh)` /
  `wpkh` / `tr`).

## [0.5.1] - 2026-06-02

### Fixed

- Transient sync failures during continuous polling no longer surface as
  `SyncState.Error`. A single failed incremental poll (a request timeout, a
  transient 5xx, a dropped socket) is now tolerated and the wallet keeps its
  last-synced state; the error is reported only after two consecutive polls
  fail. This stops the UI from flashing a spurious connection error on an
  otherwise-healthy connection. The initial full sync is unaffected — it still
  reports failure immediately once all fallback configs are exhausted.
- A tolerated failure on a new-block poll no longer leaves the wallet stuck in
  `SyncState.Syncing`: `performIncrementalSync` now snapshots the pre-poll state
  and rolls back any intermediate `Syncing` flip when the failure is tolerated.

## [0.5.0] - 2026-05-29

### Added

- Watch-only support for `wsh(sortedmulti(M, KEY1, ..., KEYN))` BIP-380 multisig
  descriptors — the format Bitkey, Sparrow, BlueWallet, and most hardware-
  multisig wallets emit. `WalletConfig.WatchOnlyDescriptor` now accepts these
  alongside single-key descriptors; `BitcoinKit` derives the correct P2WSH
  receive/change addresses and syncs them through the existing gap-limit
  scanner.
- New `MultisigDescriptor` sealed type with a `WshSortedMulti` variant, parsed
  via `MultisigDescriptor.parse(...)` or the new unified
  `OutputDescriptor.parse(...)` entry point that handles both single-key and
  multisig flavours.
- New `MultisigAddressDeriver` for computing the P2WSH address of an M-of-N
  cosigner set at a given `(change, index)` pair (BIP-67 lexicographic sort +
  BIP-141 P2WSH wrapping). Exposes an internal `deriveScripts(...)` helper
  that surfaces all the intermediate byte arrays so `MultisigKeySource` can
  share the same sort / script construction path with no duplication.
- New `WalletKeySource` abstraction in `keys/` so `PublicKeyManager` can switch
  between single-key (`HdWalletKeySource`) and multisig (`MultisigKeySource`)
  derivation strategies. Single-key behaviour is preserved verbatim.
- `ScriptType.P2WSH` variant. `AddressConverter.parseAddress` now recognises
  62-character `bc1q...` / `tb1q...` P2WSH bech32 addresses on the destination
  side.

### Changed

- `PublicKeyManager`'s constructor now takes a `WalletKeySource` instead of an
  `HDWalletManager` directly. Consumers using the public `BitcoinKit.builder(...)`
  API are unaffected. Callers constructing `PublicKeyManager` themselves —
  primarily internal tests — must wrap their `HDWalletManager` in
  `HdWalletKeySource(...)`.
- `WalletConfig.WatchOnlyDescriptor.parsedDescriptor` (the legacy single-key
  accessor) now throws `IllegalStateException` when the parsed descriptor is
  multisig. Callers that need to handle both flavours should read the new
  `parsedOutputDescriptor: OutputDescriptor` field and pattern-match the
  sum type.
- `WalletPublicKey` gains optional `scriptPubKey: ByteArray?` and
  `scriptTypeOverride: ScriptType?` fields. When set (currently only by
  `MultisigKeySource`) they take precedence over the legacy
  derive-from-pubkey-and-purpose path so address resolution and on-chain
  matching work for outputs where a single pubkey can't reconstruct the
  script.
- `AddressConverter.createScriptPubKey(WalletPublicKey)` overload added —
  short-circuits to the stored `scriptPubKey` when present and falls back to
  the legacy derivation otherwise. The legacy
  `createScriptPubKey(PublicKey, ScriptType)` and `toAddress(PublicKey, ScriptType)`
  overloads now throw on `P2WSH` since a single pubkey can't produce a P2WSH
  script.
- The `wsh()` rejection message from `Descriptor.parse` now points callers at
  `MultisigDescriptor.parse` / `OutputDescriptor.parse` instead of a generic
  "not supported."

### Notes for multisig users

- Multisig support is **watch-only**. `kit.send(...)` and
  `kit.createTransaction(...)` throw on multisig wallets — there is no PSBT
  export flow yet, so signing must happen on the hardware wallet itself.
- Only `wsh(sortedmulti(...))` is accepted. Bare `multi(...)`,
  `wsh(multi(...))` (unsorted), and `wsh(...)` wrapping miniscript are
  rejected with a typed `DescriptorException.Unsupported` that points the
  caller at the canonical sortedmulti form.

## [0.4.0] - 2026-05-24

First public release. Earlier `0.x` versions were never published to a public
repository, so this entry captures the API as it stands at the first Maven
Central upload.

### Added

- `Network.TESTNET4` plus a `SyncConfig.MempoolSpace` source — Blockstream
  doesn't serve Testnet4, so Mempool.space is the default sync source for it.
- BIP-380 output-descriptor parsing for watch-only wallet import.
- `KeyDerivation` API for deriving keys at arbitrary BIP-32 paths.
- Multiplatform logging via [Kermit](https://kermit.touchlab.co/), tagged per
  major component (`BitcoinKit`, `SyncManager`, `BlockchainExplorerApi`,
  `MultiPurposeScanner`).
- Blockstream Explorer Enterprise support: OAuth2 `client_credentials`
  exchange, automatic token attachment, transparent re-auth on 401.
- `SyncMode` parameter on `BitcoinKit.start()` for callers that want to control
  the initial sync behavior.
- Fallback sync providers via `BitcoinKit.builder().addFallbackSyncConfig(...)`
  — primary failures are reported as `WalletEvent.WalletError` and the next
  configured provider is tried.
- Sync efficiency: single-call block-tip lookup, per-address probing that only
  fetches full history when activity changed, delta tx fetching, and a cached
  block height.

### Changed

- `BitcoinKit.start()` now suspends until the first sync attempt has finished
  (`Synced` or `Error`), so balance/transaction/receive-address calls work
  immediately on return without observing `syncState`.
- `BitcoinKit.stop()` now suspends until the sync coroutine has actually
  exited, eliminating a race between `stop()` and subsequent state mutations.
- `WalletConfig.FromExtendedPrivateKey` and `WalletConfig.WatchOnly` now
  require **account-level** extended keys (BIP-32 depth 3). Master xprvs are
  rejected — deriving the account silently from a master could produce the
  wrong wallet, so callers must do that derivation themselves.
- `bitcoin-kmp` and Kermit are exposed as `api` dependencies, so consumers can
  use their types without re-declaring them.
- `ScriptType.P2SH` is now distinct from `P2SH_P2WPKH` (previously conflated).
- UTXO confirmation counts are computed from the current chain tip on read
  rather than stored on the UTXO — eliminates a class of stale-confirmation
  bugs.
- Fee and transaction-size estimation goes through a shared `FeeCalculator`
  that knows per-script-type input/output sizes.

### Fixed

- `TransactionCreator` validates amount, fee rate, and dust thresholds up
  front, returning `InvalidAmountException` instead of failing deep in
  construction.
- Post-send local state is recorded immediately so the next `receiveAddress()`
  call doesn't return an address that was just used.
- The restoration scanner aborts after too many consecutive API failures
  (`ScanException`) instead of looping silently; `BitcoinKit.scanWallet`
  accepts a `SyncConfig` for parity with normal wallet construction.
- Stale UTXOs are cleared when an address probe reports zero activity (handles
  the wallet-was-emptied-elsewhere case).
- `BlockchainExplorerApi` surfaces a clear error when `/blocks` returns an
  empty array instead of crashing with a deserialization exception.
- `Auth.toString()` masks `clientSecret` so it can't leak into logs.

### Performance

- `TransactionProcessor.findWalletKey` uses a hash-lookup index instead of a
  linear scan over every wallet key.

### Security

- Documented that Blockstream Enterprise `clientSecret` must **not** be shipped
  in distributed client binaries — anyone with the APK/IPA can extract it.
  Production setups should proxy through a backend.

[Unreleased]: https://github.com/Sour-Labs/btc-wallet-kmp/compare/v0.7.1...HEAD
[0.7.1]: https://github.com/Sour-Labs/btc-wallet-kmp/compare/v0.7.0...v0.7.1
[0.7.0]: https://github.com/Sour-Labs/btc-wallet-kmp/compare/v0.6.1...v0.7.0
[0.6.1]: https://github.com/Sour-Labs/btc-wallet-kmp/compare/v0.6.0...v0.6.1
[0.6.0]: https://github.com/Sour-Labs/btc-wallet-kmp/compare/v0.5.1...v0.6.0
[0.5.1]: https://github.com/Sour-Labs/btc-wallet-kmp/compare/v0.5.0...v0.5.1
[0.5.0]: https://github.com/Sour-Labs/btc-wallet-kmp/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/Sour-Labs/btc-wallet-kmp/releases/tag/v0.4.0
