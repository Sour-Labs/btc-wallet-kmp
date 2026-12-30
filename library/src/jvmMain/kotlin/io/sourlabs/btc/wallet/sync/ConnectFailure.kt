package io.sourlabs.btc.wallet.sync

import java.net.BindException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketException
import java.net.UnknownHostException

internal actual fun Throwable.isPlatformConnectFailure(): Boolean =
    this is ConnectException || this is NoRouteToHostException || this is UnknownHostException ||
        this is BindException || (this is SocketException && isThrownByConnect())

// An unreachable network is a plain SocketException, as is "Connection reset" on a connection
// that was made. The place tells them apart: the system's message can be in any language.
private fun SocketException.isThrownByConnect(): Boolean =
    stackTrace.any { it.className == Socket::class.java.name && it.methodName == "connect" }
