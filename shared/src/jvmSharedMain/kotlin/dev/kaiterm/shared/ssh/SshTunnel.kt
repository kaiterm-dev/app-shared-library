package dev.kaiterm.shared.ssh

import kotlinx.coroutines.*
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * A saved tunnel running on one SSH connection: `-L` (every connection to [bindHost]:[bindPort] is carried to [fixedTarget]) or
 * `-D` (a SOCKS5 proxy, [fixedTarget] null, where each client names its own destination). Every connection gets its own
 * direct-tcpip channel from [openChannel]. [bindPort] 0 picks a free port; [port] is the one in use.
 */
class SshTunnel(
    private val client: NativeSshClient,
    bindHost: String,
    bindPort: Int,
    private val fixedTarget: Pair<String, Int>?,
    private val openChannel: suspend (host: String, port: Int) -> Long
) {
    private val listener = ServerSocket(bindPort, 50, InetAddress.getByName(bindHost))
    val port: Int = listener.localPort
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val peers = ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var closed = false

    private val acceptor = scope.launch {
        try {
            while (isActive) {
                val peer = listener.accept()
                peers += peer
                launch { serve(peer) }
            }
        } catch (_: Exception) {
            // The listener was closed.
        }
    }

    private suspend fun serve(peer: Socket) {
        var channel = 0L
        try {
            val target = fixedTarget ?: socksConnect(peer) ?: return
            channel = runCatching { openChannel(target.first, target.second) }.getOrDefault(0L)
            if (fixedTarget == null) replySocks(peer, if (channel != 0L) 0 else 5)
            if (channel != 0L) pumpChannel(client, peer, channel)
        } finally {
            peer.close()
            peers -= peer
            if (channel != 0L) withContext(NonCancellable) { client.closeChannel(channel) }
        }
    }

    suspend fun close() = withContext(Dispatchers.IO) {
        if (closed) return@withContext
        closed = true
        listener.close()
        peers.forEach { runCatching { it.close() } }
        withTimeoutOrNull(5_000) { acceptor.join() }
        scope.cancel()
    }

    internal companion object {
        /** SOCKS5 without authentication, CONNECT only: the destination the client asks for, or null after refusing it. */
        fun socksConnect(peer: Socket): Pair<String, Int>? = runCatching {
            peer.soTimeout = 10_000
            val input = DataInputStream(peer.getInputStream())
            val output = peer.getOutputStream()
            if (input.readUnsignedByte() != 5) return null
            val methods = ByteArray(input.readUnsignedByte()).also(input::readFully)
            if (0 !in methods) { output.write(byteArrayOf(5, -1)); return null }
            output.write(byteArrayOf(5, 0))
            if (input.readUnsignedByte() != 5) return null
            val command = input.readUnsignedByte()
            input.readUnsignedByte()
            val host = when (input.readUnsignedByte()) {
                1 -> ByteArray(4).also(input::readFully).joinToString(".") { (it.toInt() and 0xff).toString() }
                3 -> String(ByteArray(input.readUnsignedByte()).also(input::readFully), Charsets.UTF_8)
                4 -> InetAddress.getByAddress(ByteArray(16).also(input::readFully)).hostAddress
                else -> { replySocks(peer, 8); return null }
            }
            val port = input.readUnsignedShort()
            if (command != 1) { replySocks(peer, 7); return null }
            peer.soTimeout = 0
            host to port
        }.getOrNull()

        fun replySocks(peer: Socket, code: Int) {
            runCatching { peer.getOutputStream().write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0)) }
        }
    }
}
