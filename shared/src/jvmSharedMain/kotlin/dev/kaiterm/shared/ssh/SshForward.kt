package dev.kaiterm.shared.ssh

import kotlinx.coroutines.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * A private loopback port whose connections are each carried by their own authenticated direct-tcpip channel on one
 * SSH connection, so a database driver may open as many connections as it needs (a reconnect, a separate
 * connection used to cancel a query).
 *
 * [firstChannel] is opened up front so an unreachable or refused target fails immediately; the first connection
 * reuses it and every later one calls [openChannel].
 */
class SshForward(
    private val client: NativeSshClient,
    firstChannel: Long,
    private val openChannel: suspend () -> Long
) {
    private val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int = listener.localPort
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val spareChannel = AtomicLong(firstChannel)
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
        val channel = spareChannel.getAndSet(0L).takeIf { it != 0L } ?: runCatching { openChannel() }.getOrNull()
        if (channel == null) {
            peer.close()
            peers -= peer
            return
        }
        try {
            pumpChannel(client, peer, channel)
        } finally {
            peer.close()
            peers -= peer
            withContext(NonCancellable) { client.closeChannel(channel) }
        }
    }

    suspend fun close() = withContext(Dispatchers.IO) {
        if (closed) return@withContext
        closed = true
        listener.close()
        peers.forEach { runCatching { it.close() } }
        // The acceptor finishes once every connection it started has closed its channel.
        withTimeoutOrNull(5_000) { acceptor.join() }
        scope.cancel()
        spareChannel.getAndSet(0L).takeIf { it != 0L }?.let { client.closeChannel(it) }
    }
}

/** Copies bytes both ways between [peer] and the SSH [channel] until either side closes; one broken connection never throws. */
internal suspend fun pumpChannel(client: NativeSshClient, peer: Socket, channel: Long) = try {
    coroutineScope {
        launch {
            val buffer = ByteArray(16384)
            while (isActive) {
                val count = peer.getInputStream().read(buffer)
                if (count < 0) break
                var offset = 0
                while (offset < count) {
                    val written = client.writeChannel(channel, buffer.copyOfRange(offset, count))
                    check(written > 0) { "SSH forward closed." }
                    offset += written
                }
            }
            peer.close()
        }
        val buffer = ByteArray(16384)
        while (isActive && !peer.isClosed) {
            val count = client.readChannel(channel, buffer)
            if (count < 0) break
            if (count == 0) delay(10) else peer.getOutputStream().write(buffer, 0, count)
        }
        peer.close()
    }
} catch (_: Exception) {
    // One broken connection must not take the others down.
}
