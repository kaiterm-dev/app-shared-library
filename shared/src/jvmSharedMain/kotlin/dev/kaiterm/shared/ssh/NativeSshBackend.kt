package dev.kaiterm.shared.ssh

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean

// Plain stderr logging instead of android.util.Log: this class is shared between Android and JVM
// desktop, and Android redirects System.err to logcat (tagged "System.err") for apps that don't
// silence it, so this works on both without a platform-specific logging abstraction.
private const val SSH_LOG_TAG = "KaiTerm-SSH"

private fun sshLogD(message: String) = System.err.println("D/$SSH_LOG_TAG: $message")
private fun sshLogI(message: String) = System.err.println("I/$SSH_LOG_TAG: $message")
private fun sshLogW(message: String) = System.err.println("W/$SSH_LOG_TAG: $message")
private fun sshLogE(message: String) = System.err.println("E/$SSH_LOG_TAG: $message")
private fun sshLogE(message: String, throwable: Throwable) = System.err.println("E/$SSH_LOG_TAG: $message: ${throwable.message}")

/**
 * SshBackend implementation using JNI and libssh2. Shared between Android and JVM desktop.
 */
class NativeSshBackend(
    private val nativeClient: NativeSshClient = NativeSshClient(),
    private val tcpPreflightEnabled: Boolean = nativeClient::class == NativeSshClient::class
) : SshBackend {
    override suspend fun connect(
        params: ConnectionParams,
        onProxyHostKey: (suspend (host: String, port: Int, fingerprint: String) -> Boolean)?,
        onHostKey: suspend (host: String, fingerprint: String) -> Boolean
    ): Result<SshConnection> {
        var established: SshConnection? = null
        try {
            return establish(params, onProxyHostKey, onHostKey) { established = it }
        } catch (cancelled: CancellationException) {
            // A caller cancelled while connecting never receives the connection, so nothing else would close it.
            withContext(NonCancellable) { established?.disconnect() }
            throw cancelled
        }
    }

    private suspend fun establish(
        params: ConnectionParams,
        onProxyHostKey: (suspend (host: String, port: Int, fingerprint: String) -> Boolean)?,
        onHostKey: suspend (host: String, fingerprint: String) -> Boolean,
        onEstablished: (SshConnection) -> Unit
    ): Result<SshConnection> = withContext(Dispatchers.IO) {
        if (params.host.isBlank() || params.username.isBlank()) {
            sshLogW("Rejecting SSH connection with blank host or username")
            return@withContext Result.failure(SshException(SshError.InvalidInput))
        }

        val sessionPtr = nativeClient.createSession()
        if (sessionPtr == 0L) {
            sshLogE("Failed to create native SSH session for ${params.host}:${params.port}")
            return@withContext Result.failure(SshException(SshError.Unknown("Failed to create SSH session")))
        }

        var connectionCreated = false
        try {
            val protocol = params.protocolSettings
            val proxy = protocol.proxyJump
            sshLogI("Starting SSH connection host=${params.host} port=${params.port} user=${params.username} auth=${params.authentication.logName()} timeout=${protocol.timeoutSeconds}s compression=${protocol.compression} forceSelectedAuth=${protocol.forceSelectedAuthentication} options=${protocol.sshOptions.map { it.name }} proxyJump=${proxy?.let { "${it.host}:${it.port}" } ?: "none"} tcpPreflight=$tcpPreflightEnabled")

            var resolvedHost = params.host
            var resolvedProxyHost = proxy?.host
            val candidateHosts = proxy?.let { it.hosts.ifEmpty { listOf(it.host) } } ?: params.hosts.ifEmpty { listOf(params.host) }
            if (tcpPreflightEnabled && params.probeConnectionPort && params.probeTimeoutSeconds > 0 && candidateHosts.size > 1) {
                val preflightPort = proxy?.port ?: params.port
                val preflightTimeout = params.probeTimeoutSeconds
                sshLogD("TCP preflight starting candidates=$candidateHosts port=$preflightPort target=${params.host}:${params.port} proxyJump=${proxy != null}")
                val winner = probeReachableHost(candidateHosts, preflightPort, preflightTimeout, proxy != null).getOrElse { throwable ->
                    val error = (throwable as? SshException)?.error ?: SshError.Unknown(throwable.message ?: "TCP preflight failed")
                    sshLogE("TCP preflight failed candidates=$candidateHosts port=$preflightPort target=${params.host}:${params.port} proxyJump=${proxy != null} error=${error.logMessage()}")
                    return@withContext Result.failure(SshException(error))
                }
                sshLogD("TCP preflight succeeded host=$winner port=$preflightPort target=${params.host}:${params.port} proxyJump=${proxy != null}")
                if (proxy != null) resolvedProxyHost = winner else resolvedHost = winner
                delay(params.probeStaggerMillis)
            }
            sshLogD("Calling native ssh_connect session=$sessionPtr host=$resolvedHost port=${params.port}")
            val proxyPassword = (proxy?.authentication as? SshAuthentication.Password)?.value
            val proxyPublicKey = proxy?.authentication as? SshAuthentication.PublicKey
            val proxyAgent = proxy?.authentication is SshAuthentication.Agent
            val proxyProtocol = proxy?.protocolSettings
            val rc = nativeClient.connect(
                sessionPtr = sessionPtr,
                host = resolvedHost,
                port = params.port,
                user = params.username,
                timeoutSeconds = protocol.timeoutSeconds,
                compression = protocol.compression,
                forceSelectedAuthentication = protocol.forceSelectedAuthentication,
                publicKeyAuthentication = params.authentication is SshAuthentication.PublicKey || params.authentication is SshAuthentication.Agent,
                optionNames = protocol.sshOptions.map { it.name }.toTypedArray(),
                optionValues = protocol.sshOptions.map { it.value }.toTypedArray(),
                proxyHost = resolvedProxyHost.orEmpty(),
                proxyPort = proxy?.port ?: 22,
                proxyUser = proxy?.username.orEmpty(),
                proxyPassword = proxyPassword,
                proxyPrivateKey = proxyPublicKey?.privateKey,
                proxyPassphrase = proxyPublicKey?.passphrase,
                proxyAgentAuthentication = proxyAgent,
                proxyTimeoutSeconds = proxyProtocol?.timeoutSeconds ?: 0,
                proxyCompression = proxyProtocol?.compression == true,
                proxyForceSelectedAuthentication = proxyProtocol?.forceSelectedAuthentication == true,
                proxyOptionNames = proxyProtocol?.sshOptions?.map { it.name }?.toTypedArray() ?: emptyArray(),
                proxyOptionValues = proxyProtocol?.sshOptions?.map { it.value }?.toTypedArray() ?: emptyArray(),
                proxyHostKeyCheck = if (proxy != null && onProxyHostKey != null) {
                    val hopHost = resolvedProxyHost ?: proxy.host
                    ProxyHostKeyCheck { fingerprint -> runBlocking { onProxyHostKey(hopHost, proxy.port, fingerprint) } }
                } else null
            )
            sshLogD("Native ssh_connect returned rc=$rc session=$sessionPtr host=$resolvedHost port=${params.port}")
            if (rc != 0) {
                val errorMsg = nativeClient.getError(sessionPtr).ifBlank { "SSH connection failed." }
                sshLogE("Native ssh_connect failed session=$sessionPtr host=$resolvedHost port=${params.port} error=$errorMsg")
                return@withContext Result.failure(SshException(mapError(errorMsg, SshError.ConnectionFailed(errorMsg))))
            }

            sshLogD("Fetching SSH host fingerprint session=$sessionPtr host=$resolvedHost")
            val fingerprint = nativeClient.getFingerprint(sessionPtr)
                ?: run {
                    sshLogE("Failed to retrieve SSH host fingerprint session=$sessionPtr host=$resolvedHost")
                    return@withContext Result.failure(SshException(SshError.Unknown("Failed to retrieve host fingerprint")))
                }
            sshLogD("SSH host fingerprint retrieved session=$sessionPtr fingerprint=$fingerprint")

            if (!onHostKey(resolvedHost, fingerprint)) {
                sshLogW("SSH host fingerprint rejected session=$sessionPtr host=$resolvedHost")
                return@withContext Result.failure(SshException(SshError.HostKeyMismatch))
            }

            sshLogD("Starting SSH authentication session=$sessionPtr host=${params.host} method=${params.authentication.logName()}")
            val authRc = when (val auth = params.authentication) {
                is SshAuthentication.Password -> {
                    nativeClient.authenticatePassword(sessionPtr, params.username, auth.value)
                }
                is SshAuthentication.PublicKey -> {
                    nativeClient.authenticatePublicKey(sessionPtr, params.username, auth.privateKey, auth.passphrase)
                }
                is SshAuthentication.Agent -> {
                    sshLogI("Authenticating with SSH agent session=$sessionPtr user=${params.username} hasPublicKey=${auth.publicKey.isNotBlank()} hasFingerprint=${auth.fingerprint.isNotBlank()}")
                    nativeClient.authenticateAgent(sessionPtr, params.username)
                }
            }
            sshLogD("SSH authentication returned rc=$authRc session=$sessionPtr host=${params.host} method=${params.authentication.logName()}")

            if (authRc != 0) {
                val errorMsg = nativeClient.getError(sessionPtr).ifBlank { "SSH authentication failed." }
                sshLogE("SSH authentication failed session=$sessionPtr host=${params.host} method=${params.authentication.logName()} error=$errorMsg")
                return@withContext Result.failure(SshException(mapError(errorMsg, SshError.AuthenticationFailed(errorMsg))))
            }

            connectionCreated = true
            sshLogI("SSH connection established session=$sessionPtr host=${params.host} port=${params.port}")
            val resolvedAddress = runCatching { InetAddress.getByName(resolvedHost).hostAddress }.getOrNull() ?: resolvedHost
            Result.success(NativeSshConnection(nativeClient, sessionPtr, resolvedAddress).also(onEstablished))
        } catch (e: Exception) {
            sshLogE("SSH connection threw session=$sessionPtr host=${params.host} port=${params.port}", e)
            Result.failure(e)
        } finally {
            if (!connectionCreated) {
                sshLogD("Freeing failed SSH session=$sessionPtr host=${params.host}")
                nativeClient.freeSession(sessionPtr)
            }
        }
    }

    private fun mapError(message: String, fallback: SshError = SshError.Unknown(message)): SshError {
        if (message.isBlank()) return fallback
        return when {
            message.contains("DNS", ignoreCase = true) -> SshError.DnsFailure
            message.contains("Timeout", ignoreCase = true) -> SshError.ConnectionFailed(message)
            message.contains("Connection failed", ignoreCase = true) -> SshError.ConnectionFailed(message)
            message.contains("Connection refused", ignoreCase = true) -> SshError.ConnectionFailed(message)
            message.contains("Authentication failed", ignoreCase = true) -> SshError.AuthenticationFailed(message)
            message.contains("permission denied", ignoreCase = true) -> SshError.AuthenticationFailed(message)
            else -> SshError.Unknown(message)
        }
    }

    private fun SshAuthentication.logName() = when (this) {
        is SshAuthentication.Password -> "password"
        is SshAuthentication.PublicKey -> "public-key"
        is SshAuthentication.Agent -> "ssh-agent"
    }
}

private fun preflightTcpConnection(host: String, port: Int, timeoutSeconds: Int): SshError? {
    val timeoutMillis = (timeoutSeconds.takeIf { it > 0 } ?: 30).coerceAtMost(60) * 1000
    return try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), timeoutMillis)
        }
        null
    } catch (error: UnknownHostException) {
        SshError.DnsFailure
    } catch (error: SocketTimeoutException) {
        SshError.ConnectionFailed("TCP connection to $host:$port timed out after ${timeoutMillis / 1000}s.")
    } catch (error: Exception) {
        SshError.ConnectionFailed("TCP connection to $host:$port failed: ${error.message ?: error::class.java.simpleName}.")
    }
}

/**
 * Probes all [hosts] for TCP reachability and returns the first reachable one, preserving
 * priority order, with a parallel probe and index-sorted tiebreak.
 */
private suspend fun probeReachableHost(hosts: List<String>, port: Int, timeoutSeconds: Int, proxy: Boolean = false): Result<String> = coroutineScope {
    val attempts = hosts.map { host -> host to async { preflightTcpConnection(host, port, timeoutSeconds) } }
    val resolved = attempts.map { (host, deferred) -> host to deferred.await() }
    resolved.firstOrNull { (_, error) -> error == null }
        ?.let { (host, _) -> Result.success(host) }
        ?: Result.failure(SshException(SshError.ConnectionFailed(
            "Could not connect to any ${if (proxy) "proxy host" else "host"}: " + resolved.joinToString("; ") { (host, error) -> "$host: ${error?.logMessage() ?: "unknown error"}" }
        )))
}

private fun SshError.logMessage() = when (this) {
    is SshError.ConnectionFailed -> message ?: "connection failed"
    is SshError.AuthenticationFailed -> message ?: "authentication failed"
    is SshError.Unknown -> message
    is SshError.DnsFailure -> "DNS lookup failed"
    is SshError.HostKeyMismatch -> "host key mismatch"
    is SshError.InvalidInput -> "invalid input"
}

class SshException(val error: SshError) : Exception("SSH Error: $error")

class NativeSshConnection(
    private val nativeClient: NativeSshClient,
    private val sessionPtr: Long,
    override val resolvedHost: String
) : SshConnection {
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Connected)
    override val state: Flow<ConnectionState> = _state.asStateFlow()
    private val disconnected = AtomicBoolean(false)

    override suspend fun getFingerprint(): Result<String> = withContext(Dispatchers.IO) {
        val fingerprint = nativeClient.getFingerprint(sessionPtr)
        if (fingerprint != null) {
            Result.success(fingerprint)
        } else {
            Result.failure(Exception("Failed to retrieve host fingerprint"))
        }
    }

    override suspend fun openTerminal(columns: Int, rows: Int, command: String?): Result<TerminalSession> = withContext(Dispatchers.IO) {
        if (disconnected.get()) {
            sshLogW("Rejecting terminal open on disconnected session=$sessionPtr")
            return@withContext Result.failure(Exception("SSH connection is closed"))
        }
        sshLogD("Opening terminal session=$sessionPtr columns=$columns rows=$rows")
        val channelPtr = nativeClient.openChannel(sessionPtr)
        if (channelPtr == 0L) {
            sshLogE("Failed to open SSH channel session=$sessionPtr")
            return@withContext Result.failure(Exception("Failed to open SSH channel"))
        }

        val ptyRc = nativeClient.requestPty(channelPtr, "xterm-256color", columns, rows)
        if (ptyRc != 0) {
            sshLogE("Failed to request PTY channel=$channelPtr rc=$ptyRc columns=$columns rows=$rows")
            nativeClient.closeChannel(channelPtr)
            return@withContext Result.failure(Exception("Failed to request PTY"))
        }

        val shellRc = if (command == null) nativeClient.shell(channelPtr) else nativeClient.execute(channelPtr, command)
        if (shellRc != 0) {
            sshLogE("Failed to start terminal channel=$channelPtr rc=$shellRc")
            nativeClient.closeChannel(channelPtr)
            return@withContext Result.failure(Exception("Failed to start terminal"))
        }

        sshLogI("Terminal shell opened session=$sessionPtr channel=$channelPtr columns=$columns rows=$rows")
        Result.success(NativeTerminalSession(nativeClient, channelPtr))
    }

    suspend fun openForward(host: String, port: Int): SshForward = withContext(Dispatchers.IO) {
        check(!disconnected.get()) { "SSH connection is closed." }
        val first = nativeClient.openDirectChannel(sessionPtr, host, port)
        check(first != 0L) { nativeClient.getError(sessionPtr) }
        SshForward(nativeClient, first) {
            check(!disconnected.get()) { "SSH connection is closed." }
            withContext(Dispatchers.IO) {
                nativeClient.openDirectChannel(sessionPtr, host, port).also { check(it != 0L) { nativeClient.getError(sessionPtr) } }
            }
        }
    }

    /** A `-L` ([target] given) or `-D` (null) tunnel on this connection; [bindPort] 0 picks a free port. */
    suspend fun openTunnel(bindHost: String, bindPort: Int, target: Pair<String, Int>?): SshTunnel = withContext(Dispatchers.IO) {
        check(!disconnected.get()) { "SSH connection is closed." }
        SshTunnel(nativeClient, bindHost, bindPort, target) { host, port ->
            check(!disconnected.get()) { "SSH connection is closed." }
            withContext(Dispatchers.IO) {
                nativeClient.openDirectChannel(sessionPtr, host, port).also { check(it != 0L) { nativeClient.getError(sessionPtr) } }
            }
        }
    }

    /** A native `-R` tunnel. The SSH server listens on [bindHost]:[bindPort] and relays to [target]. */
    suspend fun openRemoteTunnel(bindHost: String, bindPort: Int, target: Pair<String, Int>): RemoteSshTunnel = withContext(Dispatchers.IO) {
        check(!disconnected.get()) { "SSH connection is closed." }
        val listener = nativeClient.openRemoteListener(sessionPtr, bindHost, bindPort)
        check(listener != 0L) { nativeClient.getError(sessionPtr) }
        RemoteSshTunnel(nativeClient, listener, target)
    }

    override suspend fun openSftp(): Result<FileTransferSession> = withContext(Dispatchers.IO) {
        if (disconnected.get()) {
            sshLogW("Rejecting SFTP open on disconnected session=$sessionPtr")
            return@withContext Result.failure(Exception("SSH connection is closed"))
        }
        sshLogD("Opening SFTP session=$sessionPtr")
        val sftpPtr = nativeClient.openSftp(sessionPtr)
        if (sftpPtr == 0L) {
            val error = nativeClient.getError(sessionPtr).ifBlank { "Failed to open SFTP session." }
            sshLogE("Failed to open SFTP session=$sessionPtr error=$error")
            Result.failure(Exception(error))
        } else {
            sshLogI("SFTP session opened session=$sessionPtr sftp=$sftpPtr")
            Result.success(NativeSftpSession(nativeClient, sftpPtr))
        }
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        if (!disconnected.compareAndSet(false, true)) return@withContext
        _state.value = ConnectionState.Disconnected
        sshLogI("Disconnecting SSH session=$sessionPtr")
        nativeClient.freeSession(sessionPtr)
    }
}

class NativeFileTransferBackend(
    private val sshBackend: SshBackend = NativeSshBackend()
) : FileTransferBackend {
    override suspend fun connect(
        params: FileTransferParams,
        onProxyHostKey: (suspend (host: String, port: Int, fingerprint: String) -> Boolean)?,
        onHostKey: suspend (host: String, fingerprint: String) -> Boolean
    ): Result<FileTransferSession> = when (params.protocol) {
        FileTransferProtocol.SFTP -> connectSftp(params, onProxyHostKey, onHostKey)
        FileTransferProtocol.FTP -> NativeFtpSession.connect(params, onHostKey)
    }

    private suspend fun connectSftp(
        params: FileTransferParams,
        onProxyHostKey: (suspend (host: String, port: Int, fingerprint: String) -> Boolean)?,
        onHostKey: suspend (host: String, fingerprint: String) -> Boolean
    ): Result<FileTransferSession> {
        val authentication = params.authentication
            ?: return Result.failure(Exception("SFTP requires SSH authentication."))
        val sshParams = ConnectionParams(
            host = params.host,
            port = params.port,
            username = params.username,
            authentication = authentication,
            protocolSettings = params.sshProtocolSettings,
            hosts = params.hosts,
            probeConnectionPort = params.probeConnectionPort,
            probeTimeoutSeconds = params.probeTimeoutSeconds,
            probeStaggerMillis = params.probeStaggerMillis
        )
        return sshBackend.connect(sshParams, onProxyHostKey, onHostKey).fold(
            onSuccess = { connection ->
                val opened = try {
                    connection.openSftp()
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) { connection.disconnect() }
                    throw cancelled
                }
                opened.fold(
                    onSuccess = { session -> Result.success(SshBackedFileTransferSession(connection, session)) },
                    onFailure = { error ->
                        connection.disconnect()
                        Result.failure(error)
                    }
                )
            },
            onFailure = { Result.failure(it) }
        )
    }
}

private class SshBackedFileTransferSession(
    private val connection: SshConnection,
    private val session: FileTransferSession
) : FileTransferSession {
    override suspend fun list(path: String): Result<List<RemoteFileEntry>> = session.list(path)
    override suspend fun createDirectory(path: String): Result<Unit> = session.createDirectory(path)
    override suspend fun delete(path: String, directory: Boolean): Result<Unit> = session.delete(path, directory)
    override suspend fun download(path: String, onChunk: suspend (ByteArray, Int) -> Unit): Result<Unit> = session.download(path, onChunk)
    override suspend fun upload(path: String, nextChunk: suspend (ByteArray) -> Int): Result<Unit> = session.upload(path, nextChunk)
    override suspend fun rename(from: String, to: String): Result<Unit> = session.rename(from, to)
    override suspend fun setPermissions(path: String, mode: Int): Result<Unit> = session.setPermissions(path, mode)
    override suspend fun absolutePath(path: String): Result<String> = session.absolutePath(path)
    override suspend fun close() {
        session.close()
        connection.disconnect()
    }
}

/** Also reused by [NativeFtpSession] so both protocols agree on transfer chunk size. */
private const val TRANSFER_CHUNK_BYTES = 32 * 1024

private class NativeSftpSession(
    private val nativeClient: NativeSshClient,
    private val sftpPtr: Long
) : FileTransferSession {
    override suspend fun list(path: String): Result<List<RemoteFileEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            nativeClient.listSftpDirectory(sftpPtr, path.ifBlank { "." })
                .mapNotNull(::decodeNativeEntry)
                .sortedWith(compareByDescending<RemoteFileEntry> { it.directory }.thenBy { it.name.lowercase() })
        }
    }

    override suspend fun createDirectory(path: String): Result<Unit> = sftpOperation("Create folder") {
        nativeClient.makeSftpDirectory(sftpPtr, path)
    }

    override suspend fun delete(path: String, directory: Boolean): Result<Unit> = sftpOperation("Delete") {
        if (directory) nativeClient.removeSftpDirectory(sftpPtr, path) else nativeClient.removeSftpFile(sftpPtr, path)
    }

    override suspend fun rename(from: String, to: String): Result<Unit> = sftpOperation("Rename") { nativeClient.renameSftp(sftpPtr, from, to) }

    override suspend fun setPermissions(path: String, mode: Int): Result<Unit> = sftpOperation("Change permissions") { nativeClient.chmodSftp(sftpPtr, path, mode) }

    override suspend fun absolutePath(path: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching { nativeClient.realpathSftp(sftpPtr, path.ifBlank { "." }) ?: error("Resolve path failed: ${nativeClient.sftpError(sftpPtr)}") }
            .onFailure { if (it is CancellationException) throw it }
    }

    override suspend fun download(path: String, onChunk: suspend (ByteArray, Int) -> Unit): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val filePtr = nativeClient.openSftpFile(sftpPtr, path, false)
                if (filePtr == 0L) error("Download failed: ${nativeClient.sftpError(sftpPtr)}")
                try {
                    val buffer = ByteArray(TRANSFER_CHUNK_BYTES)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = nativeClient.readSftpFile(filePtr, buffer)
                        if (count == 0) break
                        if (count < 0) error("Download failed: ${nativeClient.sftpError(sftpPtr)}")
                        onChunk(buffer, count)
                    }
                } finally {
                    withContext(NonCancellable) { nativeClient.closeSftpFile(filePtr) }
                }
            }.onFailure { if (it is CancellationException) throw it }
        }

    override suspend fun upload(path: String, nextChunk: suspend (ByteArray) -> Int): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val filePtr = nativeClient.openSftpFile(sftpPtr, path, true)
                if (filePtr == 0L) error("Upload failed: ${nativeClient.sftpError(sftpPtr)}")
                try {
                    val buffer = ByteArray(TRANSFER_CHUNK_BYTES)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = nextChunk(buffer)
                        if (count <= 0) break
                        val written = nativeClient.writeSftpFile(filePtr, buffer, count)
                        if (written < 0) error("Upload failed: ${nativeClient.sftpError(sftpPtr)}")
                    }
                } finally {
                    withContext(NonCancellable) { nativeClient.closeSftpFile(filePtr) }
                }
            }.onFailure { if (it is CancellationException) throw it }
        }

    override suspend fun close() = withContext(Dispatchers.IO) {
        nativeClient.closeSftp(sftpPtr)
    }

    private suspend fun sftpOperation(label: String, block: () -> Int): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val rc = block()
            if (rc != 0) error("$label failed: ${nativeClient.sftpError(sftpPtr)}")
        }.onFailure { if (it is CancellationException) throw it }
    }

    private fun decodeNativeEntry(value: String): RemoteFileEntry? {
        val parts = value.split('\u001f')
        if (parts.size < 6) return null
        val name = parts[0]
        if (name == "." || name == "..") return null
        val directory = parts[1] == "1"
        return RemoteFileEntry(
            name = name,
            path = parts[2],
            directory = directory,
            size = parts[3].toLongOrNull() ?: 0L,
            permissions = parts[4],
            modifiedSeconds = parts[5].toLongOrNull() ?: 0L
        )
    }
}

private class NativeFtpSession private constructor(
    private var control: Socket,
    private var reader: BufferedReader,
    private var writer: BufferedWriter,
    private val params: FileTransferParams,
    private val tls: FtpTls?
) : FileTransferSession {
    private val commandLock = Mutex()
    private var controlSecured = false
    private var dataProtected = false

    /** Only a protected control connection *and* protected data connections count as encrypted. */
    override val encrypted: Boolean get() = controlSecured && dataProtected

    override suspend fun list(path: String): Result<List<RemoteFileEntry>> = ftpOperation {
        binaryMode()
        val rows = withDataConnection("LIST ${path.ifBlank { "." }}", "LIST") { data ->
            data.getInputStream().bufferedReader().useLines { lines ->
                lines.mapNotNull { parseFtpListLine(it, path.ifBlank { "." }) }.toList()
            }
        }
        rows.sortedWith(compareByDescending<RemoteFileEntry> { it.directory }.thenBy { it.name.lowercase() })
    }

    override suspend fun createDirectory(path: String): Result<Unit> = ftpOperation {
        send("MKD $path")
        expectPositive(readReply(), "MKD")
    }

    override suspend fun delete(path: String, directory: Boolean): Result<Unit> = ftpOperation {
        val command = if (directory) "RMD" else "DELE"
        send("$command $path")
        expectPositive(readReply(), command)
    }

    override suspend fun rename(from: String, to: String): Result<Unit> = ftpOperation {
        send("RNFR $from")
        val ready = readReply()
        if (ready.code != 350) error("FTP RNFR failed with ${ready.code}: ${ready.message}")
        send("RNTO $to")
        expectPositive(readReply(), "RNTO")
    }

    override suspend fun setPermissions(path: String, mode: Int): Result<Unit> = ftpOperation {
        send("SITE CHMOD ${Integer.toOctalString(mode and 0xFFF)} $path")
        expectPositive(readReply(), "SITE CHMOD")
    }

    override suspend fun absolutePath(path: String): Result<String> = ftpOperation {
        // PWD is the only way to learn a directory name; any other path is returned as given.
        if (path.isNotBlank() && path != ".") return@ftpOperation path
        send("PWD")
        val reply = readReply()
        expectPositive(reply, "PWD")
        Regex("\"((?:[^\"]|\"\")*)\"").find(reply.message)?.groupValues?.get(1)?.replace("\"\"", "\"")
            ?: error("FTP server did not return a working directory.")
    }

    /** Explicit FTPS: AUTH TLS, then the control connection continues inside TLS. False if the server declined and TLS is optional. */
    private fun negotiateTls(): Boolean {
        val tls = tls ?: return false
        send("AUTH TLS")
        val reply = readReply()
        if (reply.code !in 200..299) {
            if (params.ftpSettings.tls == "required") error("The FTP server does not support TLS (${reply.code}).")
            return false
        }
        val secure = tls.wrap(control)
        control = secure
        reader = BufferedReader(InputStreamReader(secure.getInputStream(), Charsets.UTF_8))
        writer = BufferedWriter(OutputStreamWriter(secure.getOutputStream(), Charsets.UTF_8))
        controlSecured = true
        return true
    }

    /** After login: PBSZ 0 and PROT P so file data and listings are encrypted too. */
    private fun protectDataConnections() {
        send("PBSZ 0")
        val sized = readReply()
        send("PROT P")
        val protect = readReply()
        if (sized.code in 200..299 && protect.code in 200..299) { dataProtected = true; return }
        if (params.ftpSettings.tls == "required") error("The FTP server would not encrypt data connections (${protect.code}).")
    }

    private fun protect(data: Socket): Socket = if (dataProtected) checkNotNull(tls).wrap(data) else data

    override suspend fun download(path: String, onChunk: suspend (ByteArray, Int) -> Unit): Result<Unit> = ftpOperation {
        binaryMode()
        withDataConnection("RETR $path", "RETR") { data ->
            val stream = data.getInputStream()
            val buffer = ByteArray(TRANSFER_CHUNK_BYTES)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = stream.read(buffer)
                if (count <= 0) break
                onChunk(buffer, count)
            }
        }
    }

    override suspend fun upload(path: String, nextChunk: suspend (ByteArray) -> Int): Result<Unit> = ftpOperation {
        binaryMode()
        withDataConnection("STOR $path", "STOR") { data ->
            val stream = data.getOutputStream()
            val buffer = ByteArray(TRANSFER_CHUNK_BYTES)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = nextChunk(buffer)
                if (count <= 0) break
                stream.write(buffer, 0, count)
            }
            stream.flush()
        }
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        runCatching { send("QUIT") }
        runCatching { control.close() }
        Unit
    }

    private suspend fun <T> ftpOperation(block: suspend () -> T): Result<T> = withContext(Dispatchers.IO) {
        commandLock.withLock {
            runCatching { block() }.onFailure { if (it is CancellationException) throw it }
        }
    }

    private fun binaryMode() {
        send("TYPE I")
        expectPositive(readReply(), "TYPE")
    }

    /** Sends [command] and expects either an immediate 1xx (data socket already open) or a positive final reply. */
    private fun startDataCommand(command: String) {
        send(command)
        val reply = readReply()
        if (reply.code !in 100..199) expectPositive(reply, command.substringBefore(' '))
    }

    /**
     * Runs [command] over a fresh data connection (passive or active per [FtpProtocolSettings]) and
     * hands the connected socket to [block]. The data socket is always closed *before* the final
     * control-connection reply is read: `LIST`/`RETR` work either way since the server closes first,
     * but `STOR` would deadlock against the read timeout if the reply were read while still open,
     * since the server doesn't send its completion reply until the client closes the data connection.
     */
    private suspend fun <T> withDataConnection(command: String, verb: String, block: suspend (Socket) -> T): T =
        if (params.ftpSettings.active && !params.ftpSettings.passive) activeDataConnection(command, verb, block)
        else passiveDataConnection(command, verb, block)

    private suspend fun <T> passiveDataConnection(command: String, verb: String, block: suspend (Socket) -> T): T {
        val passive = enterPassiveMode()
        val data = Socket()
        data.soTimeout = timeoutMillis()
        data.connect(InetSocketAddress(control.inetAddress, passive), timeoutMillis())
        startDataCommand(command)
        val channel = try { protect(data) } catch (error: Exception) { data.close(); throw error }
        val result = try {
            block(channel)
        } catch (error: Exception) {
            channel.close()
            discardCompletionReply()
            throw error
        } finally {
            channel.close()
        }
        expectPositive(readReply(), "$verb completion")
        return result
    }

    /** After a failed or interrupted transfer the server still reports how it ended; left unread, that reply would answer the next command. */
    private fun discardCompletionReply() {
        runCatching { readReply() }
    }

    private suspend fun <T> activeDataConnection(command: String, verb: String, block: suspend (Socket) -> T): T {
        val listener = ServerSocket()
        listener.reuseAddress = true
        listener.bind(InetSocketAddress(control.localAddress, 0), 1)
        listener.soTimeout = timeoutMillis()
        return try {
            val address = requireNotNull(listener.inetAddress.hostAddress) { "Could not determine the active FTP listener address." }.substringBefore('%')
            val port = listener.localPort
            val portCommand = if (listener.inetAddress is Inet4Address) {
                "PORT ${address.replace('.', ',')},${port / 256},${port % 256}"
            } else {
                "EPRT |2|$address|$port|"
            }
            send(portCommand)
            expectPositive(readReply(), portCommand.substringBefore(' '))
            startDataCommand(command)
            val data = listener.accept()
            data.soTimeout = timeoutMillis()
            val channel = try { protect(data) } catch (error: Exception) { data.close(); throw error }
            val result = try {
                block(channel)
            } catch (error: Exception) {
                channel.close()
                discardCompletionReply()
                throw error
            } finally {
                channel.close()
            }
            expectPositive(readReply(), "$verb completion")
            result
        } finally {
            listener.close()
        }
    }

    /** The data port to connect to. The address in the reply is ignored: data goes to the host the control connection reached. */
    private fun enterPassiveMode(): Int {
        send("PASV")
        val reply = readReply()
        expectPositive(reply, "PASV")
        val match = Regex("""\((\d+),(\d+),(\d+),(\d+),(\d+),(\d+)\)""").find(reply.message)
            ?: error("FTP server did not return a passive address.")
        val values = match.groupValues.drop(1).map { it.toInt() }
        return values[4] * 256 + values[5]
    }

    private fun send(command: String) {
        require(command.none { it == '\r' || it == '\n' }) { "FTP commands cannot contain line breaks." }
        if (params.ftpSettings.trace || params.ftpSettings.verbose) {
            sshLogD("FTP send host=${params.host} command=${command.substringBefore(' ')}")
        }
        writer.write(command)
        writer.write("\r\n")
        writer.flush()
    }

    private fun readReply(): FtpReply {
        val first = reader.readLine() ?: error("FTP control connection closed.")
        val code = first.take(3).toIntOrNull() ?: error("Invalid FTP reply: $first")
        val lines = mutableListOf(first)
        if (first.length > 3 && first[3] == '-') {
            while (true) {
                val line = reader.readLine() ?: error("FTP multiline reply was not completed.")
                lines += line
                if (line.startsWith("$code ")) break
            }
        }
        if (params.ftpSettings.trace || params.ftpSettings.verbose) {
            sshLogD("FTP reply host=${params.host} code=$code")
        }
        return FtpReply(code, lines.joinToString("\n"))
    }

    private fun expectPositive(reply: FtpReply, command: String) {
        if (reply.code !in 200..399) error("FTP $command failed with ${reply.code}: ${reply.message}")
    }

    private fun timeoutMillis() = (params.ftpSettings.timeoutSeconds.takeIf { it > 0 } ?: 30).coerceAtMost(120) * 1000

    companion object {
        suspend fun connect(
            params: FileTransferParams,
            onCertificate: suspend (host: String, fingerprint: String) -> Boolean
        ): Result<FileTransferSession> = withContext(Dispatchers.IO) {
            runCatching {
                val timeoutSeconds = (params.ftpSettings.timeoutSeconds.takeIf { it > 0 } ?: 30).coerceAtMost(120)
                val candidateHosts = params.hosts.ifEmpty { listOf(params.host) }
                val host = if (params.probeConnectionPort && params.probeTimeoutSeconds > 0 && candidateHosts.size > 1) {
                    probeReachableHost(candidateHosts, params.port, params.probeTimeoutSeconds).getOrThrow()
                        .also { delay(params.probeStaggerMillis) }
                } else {
                    params.host
                }
                val socket = Socket()
                socket.soTimeout = timeoutSeconds * 1000
                socket.connect(InetSocketAddress(host, params.port), socket.soTimeout)
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
                val tls = if (params.ftpSettings.tls == "off") null else FtpTls(host, params.port) { fingerprint ->
                    runBlocking { onCertificate("$host (FTPS certificate)", fingerprint) }
                }
                val session = NativeFtpSession(socket, reader, writer, params, tls)
                session.expectPositive(session.readReply(), "connect")
                session.negotiateTls()
                session.send("USER ${params.username}")
                val userReply = session.readReply()
                if (userReply.code == 331) {
                    session.send("PASS ${params.password.orEmpty()}")
                    session.expectPositive(session.readReply(), "login")
                } else {
                    session.expectPositive(userReply, "login")
                }
                if (session.controlSecured) session.protectDataConnections()
                sshLogI("FTP connection established host=$host port=${params.port} user=${params.username} encrypted=${session.encrypted}")
                session
            }
        }
    }
}

private data class FtpReply(val code: Int, val message: String)

private fun parseFtpListLine(line: String, parentPath: String): RemoteFileEntry? {
    if (line.isBlank()) return null
    val parts = line.trim().split(Regex("\\s+"), limit = 9)
    if (parts.size < 9) return null
    val name = parts[8].substringBefore(" -> ")
    if (name == "." || name == "..") return null
    val directory = parts[0].firstOrNull() == 'd'
    val path = joinRemotePath(parentPath, name)
    return RemoteFileEntry(
        name = name,
        path = path,
        directory = directory,
        size = parts[4].toLongOrNull() ?: 0L,
        permissions = parts[0]
    )
}

private fun joinRemotePath(parent: String, name: String): String {
    val normalized = parent.ifBlank { "." }
    return if (normalized == "." || normalized == "/") "/$name" else "${normalized.trimEnd('/')}/$name"
}

class NativeTerminalSession(
    private val nativeClient: NativeSshClient,
    private val channelPtr: Long
) : TerminalSession {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val _output = MutableSharedFlow<ByteArray>(replay = 0)
    override val output: Flow<ByteArray> = _output.asSharedFlow()
    private val _closed = MutableSharedFlow<Unit>(replay = 1)
    override val closed: Flow<Unit> = _closed.asSharedFlow()
    @Volatile
    private var isClosed = false

    init {
        sshLogD("Starting terminal reader channel=$channelPtr")
        scope.launch {
            val buffer = ByteArray(4096)
            while (isActive) {
                val nbytes = nativeClient.readChannel(channelPtr, buffer)
                if (nbytes > 0) {
                    _output.emit(buffer.copyOf(nbytes))
                } else if (nbytes < 0) {
                    // Channel closed or error
                    markClosed()
                    sshLogE("Terminal reader stopped after read failure channel=$channelPtr rc=$nbytes")
                    break
                } else {
                    // No data, wait a bit to avoid CPU spin
                    delay(10)
                }
            }
        }
    }

    override suspend fun write(data: ByteArray) = withContext(Dispatchers.IO) {
        if (isClosed || data.isEmpty()) return@withContext
        var offset = 0
        while (offset < data.size) {
            val written = nativeClient.writeChannel(channelPtr, data.copyOfRange(offset, data.size))
            if (written <= 0) {
                markClosed()
                sshLogE("Failed to write terminal data channel=$channelPtr requested=${data.size - offset} rc=$written")
                throw Exception("Failed to write to SSH channel")
            }
            offset += written
        }
        Unit
    }

    override suspend fun resize(columns: Int, rows: Int) = withContext(Dispatchers.IO) {
        if (!isClosed && columns > 0 && rows > 0) {
            val rc = nativeClient.resizePty(channelPtr, columns, rows)
            if (rc != 0) {
                sshLogE("Failed to resize PTY channel=$channelPtr columns=$columns rows=$rows rc=$rc")
            }
        }
        Unit
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        if (isClosed) return@withContext
        markClosed()
        scope.cancel()
        sshLogD("Closing terminal channel=$channelPtr")
        nativeClient.closeChannel(channelPtr)
    }

    private fun markClosed() {
        if (isClosed) return
        isClosed = true
        _closed.tryEmit(Unit)
    }
}
