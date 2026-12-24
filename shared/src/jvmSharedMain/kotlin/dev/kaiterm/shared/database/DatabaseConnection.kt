package dev.kaiterm.shared.database

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

/** Redirect only the transport; the JDBC driver retains the real host for TLS verification. */
class DatabaseSocketFactory : SocketFactory() {
    companion object {
        val forwardPort = ThreadLocal<Int?>()
        val connectedSocket = ThreadLocal<Socket?>()
    }

    override fun createSocket(): Socket {
        val port = forwardPort.get()
        return object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                super.connect(if (port != null) InetSocketAddress("127.0.0.1", port) else endpoint, timeout)
            }
        }.also { connectedSocket.set(it) }
    }

    override fun createSocket(host: String, port: Int): Socket = createSocket().apply { connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: InetAddress, port: Int): Socket = createSocket(host.hostAddress!!, port)
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        createSocket().apply { bind(InetSocketAddress(local, localPort)); connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        createSocket(host.hostAddress!!, port, local, localPort)
}
