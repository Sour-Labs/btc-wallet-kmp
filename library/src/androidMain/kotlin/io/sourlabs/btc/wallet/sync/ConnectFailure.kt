package io.sourlabs.btc.wallet.sync

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException

internal actual fun Throwable.isPlatformConnectFailure(): Boolean =
    this is ConnectException || this is NoRouteToHostException || this is UnknownHostException
