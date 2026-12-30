package io.sourlabs.btc.wallet.sync

import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketImpl
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConnectFailureTest {

    /** A system whose network fails each connection attempt with [failure]. */
    private class FailingImpl(private val failure: () -> SocketException) : SocketImpl() {
        override fun connect(address: SocketAddress, timeout: Int) = throw failure()
        override fun connect(host: String, port: Int) = throw failure()
        override fun connect(address: InetAddress, port: Int) = throw failure()
        override fun create(stream: Boolean) = Unit
        override fun bind(host: InetAddress, port: Int) = Unit
        override fun listen(backlog: Int) = Unit
        override fun accept(s: SocketImpl) = Unit
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
        override fun available() = 0
        override fun close() = Unit
        override fun sendUrgentData(data: Int) = Unit
        override fun setOption(optID: Int, value: Any) = Unit
        override fun getOption(optID: Int): Any = 0
    }

    private class FailingSocket(failure: () -> SocketException) : Socket(FailingImpl(failure))

    private fun connectFailure(failure: () -> SocketException): SocketException = assertFailsWith {
        FailingSocket(failure).connect(InetSocketAddress(InetAddress.getLoopbackAddress(), 1), 1_000)
    }

    @Test
    fun anUnreachableNetworkIsAConnectFailure() {
        assertTrue(connectFailure { SocketException("Network is unreachable") }.isPlatformConnectFailure())
        assertTrue(connectFailure { BindException("Can't assign requested address") }.isPlatformConnectFailure())
    }

    @Test
    fun aConnectionThatBreaksLaterIsNot() {
        assertFalse(SocketException("Connection reset").isPlatformConnectFailure())
    }
}
