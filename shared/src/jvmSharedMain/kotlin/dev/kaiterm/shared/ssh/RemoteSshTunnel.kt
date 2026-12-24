package dev.kaiterm.shared.ssh

import kotlinx.coroutines.*
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/** A native libssh2 remote forward. Connections accepted by the SSH server are relayed to [target]. */
class RemoteSshTunnel(
    private val client: NativeSshClient,
    private val listener: Long,
    private val target: Pair<String, Int>
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val peers = ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var closed = false

    private val acceptor = scope.launch {
        while (isActive && !closed) {
            val channel = client.acceptRemoteChannel(listener)
            if (channel != 0L) launch { serve(channel) }
        }
    }

    private suspend fun serve(channel: Long) {
        try {
            Socket(target.first, target.second).use { peer ->
                peers += peer
                try { pumpChannel(client, peer, channel) } finally { peers -= peer }
            }
        } finally {
            withContext(NonCancellable) { client.closeChannel(channel) }
        }
    }

    suspend fun close() = withContext(Dispatchers.IO) {
        if (closed) return@withContext
        closed = true
        client.closeRemoteListener(listener)
        // Closing a peer ends its serve(), which is the only place that closes the channel: closing it here too would free it twice.
        peers.forEach { runCatching { it.close() } }
        withTimeoutOrNull(5_000) { acceptor.join() }
        scope.cancel()
    }
}
