package io.sourlabs.btc.wallet.sync

// Ktor's CIO engine reports an unknown host and a connect timeout with its common types. A
// refused connection stays unclear here, which keeps the spend recorded.
internal actual fun Throwable.isPlatformConnectFailure(): Boolean = false
