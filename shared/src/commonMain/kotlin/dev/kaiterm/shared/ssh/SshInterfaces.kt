package dev.kaiterm.shared.ssh

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/**
 * Represents errors that can occur during SSH operations.
 */
sealed class SshError {
    object InvalidInput : SshError()
    object DnsFailure : SshError()
    data class ConnectionFailed(val message: String? = null) : SshError()
    data class AuthenticationFailed(val message: String? = null) : SshError()
    object HostKeyMismatch : SshError()
    data class Unknown(val message: String) : SshError()
}

/**
 * Represents the current state of an SSH connection.
 */
sealed class ConnectionState {
    object Disconnected : ConnectionState()
    object Connecting : ConnectionState()
    object Authenticating : ConnectionState()
    object Connected : ConnectionState()
    data class Failed(val error: SshError) : ConnectionState()
}

/**
 * Parameters required to establish an SSH connection.
 */
@Serializable
data class ConnectionParams(
    val host: String,
    val port: Int = 22,
    val username: String,
    val authentication: SshAuthentication,
    val protocolSettings: SshProtocolSettings = SshProtocolSettings(),
    val hosts: List<String> = listOf(host),
    val probeConnectionPort: Boolean = false,
    val probeTimeoutSeconds: Int = 0,
    val probeStaggerMillis: Long = 0
)

@Serializable
data class SshProtocolSettings(
    val timeoutSeconds: Int = 30,
    val compression: Boolean = false,
    val forceSelectedAuthentication: Boolean = false,
    val persistence: String = "none",
    val sshOptions: List<SshOption> = emptyList(),
    val proxyJump: SshProxyJump? = null,
    /** A [HostKeyChecking] value: how an unknown or changed host key is treated. */
    val hostKeyChecking: String = "ask",
    /** An OpenSSH known_hosts file whose matching keys are trusted without asking (desktop only). */
    val knownHostsFile: String = ""
)

@Serializable
data class SshOption(
    val name: String,
    val value: String
)

@Serializable
data class SshProxyJump(
    val host: String,
    val port: Int = 22,
    val username: String,
    val authentication: SshAuthentication,
    val protocolSettings: SshProtocolSettings = SshProtocolSettings(),
    val hosts: List<String> = listOf(host)
)

/**
 * Supported SSH authentication methods.
 */
@Serializable
sealed class SshAuthentication {
    @Serializable
    data class Password(val value: String) : SshAuthentication()
    @Serializable
    data class PublicKey(val privateKey: String, val passphrase: String? = null) : SshAuthentication()
    @Serializable
    data class Agent(val publicKey: String = "", val fingerprint: String = "") : SshAuthentication()
}

/**
 * Main entry point for creating SSH connections.
 */
interface SshBackend {
    suspend fun connect(
        params: ConnectionParams,
        /** Verifies a proxy-jump host's key (host, port, fingerprint) before authenticating to it; null skips the check. */
        onProxyHostKey: (suspend (host: String, port: Int, fingerprint: String) -> Boolean)? = null,
        onHostKey: suspend (host: String, fingerprint: String) -> Boolean
    ): Result<SshConnection>
}

/**
 * Represents an established SSH session.
 */
interface SshConnection {
    val state: Flow<ConnectionState>
    val resolvedHost: String
    suspend fun getFingerprint(): Result<String>
    suspend fun openTerminal(columns: Int, rows: Int, command: String? = null): Result<TerminalSession>
    suspend fun openSftp(): Result<FileTransferSession>
    suspend fun disconnect()
}

@Serializable
data class FileTransferParams(
    val protocol: FileTransferProtocol,
    val host: String,
    val port: Int,
    val username: String,
    val authentication: SshAuthentication? = null,
    val password: String? = null,
    val sshProtocolSettings: SshProtocolSettings = SshProtocolSettings(),
    val ftpSettings: FtpProtocolSettings = FtpProtocolSettings(),
    val hosts: List<String> = listOf(host),
    val probeConnectionPort: Boolean = false,
    val probeTimeoutSeconds: Int = 0,
    val probeStaggerMillis: Long = 0
)

@Serializable
enum class FileTransferProtocol {
    SFTP,
    FTP
}

@Serializable
data class FtpProtocolSettings(
    val active: Boolean = false,
    val passive: Boolean = false,
    val trace: Boolean = false,
    val verbose: Boolean = false,
    val timeoutSeconds: Int = 30,
    /** Explicit FTPS (RFC 4217): "auto" uses TLS when the server offers it, "required" fails without it, "off" never uses it. */
    val tls: String = "auto",
    /** A [HostKeyChecking] value, applied to the server certificate. */
    val hostKeyChecking: String = "ask"
)

@Serializable
data class RemoteFileEntry(
    val name: String,
    val path: String,
    val directory: Boolean,
    val size: Long = 0,
    val permissions: String = "",
    val modifiedSeconds: Long = 0
)

interface FileTransferSession {
    suspend fun list(path: String): Result<List<RemoteFileEntry>>
    suspend fun createDirectory(path: String): Result<Unit>
    suspend fun delete(path: String, directory: Boolean): Result<Unit>

    /** Reads [path] and hands each chunk to [onChunk]. The buffer is reused; do not retain it. */
    suspend fun download(path: String, onChunk: suspend (buffer: ByteArray, length: Int) -> Unit): Result<Unit>

    /** Writes [path], asking [nextChunk] to fill the supplied buffer. Return <= 0 for end of file. */
    suspend fun upload(path: String, nextChunk: suspend (buffer: ByteArray) -> Int): Result<Unit>

    /** Renames or moves [from] to [to]. */
    suspend fun rename(from: String, to: String): Result<Unit> = Result.failure(UnsupportedOperationException("Rename is not supported."))

    /** Sets the permission bits of [path], for example `0b110_100_100` (octal 644). */
    suspend fun setPermissions(path: String, mode: Int): Result<Unit> = Result.failure(UnsupportedOperationException("Changing permissions is not supported."))

    /** The absolute form of [path] on the server (`"."` is the working directory). */
    suspend fun absolutePath(path: String): Result<String> = Result.failure(UnsupportedOperationException("Resolving paths is not supported."))

    /** False for an FTP connection that could not be encrypted; SFTP is always encrypted. */
    val encrypted: Boolean get() = true

    suspend fun close()
}

interface FileTransferBackend {
    suspend fun connect(
        params: FileTransferParams,
        onProxyHostKey: (suspend (host: String, port: Int, fingerprint: String) -> Boolean)? = null,
        onHostKey: suspend (host: String, fingerprint: String) -> Boolean
    ): Result<FileTransferSession>
}

/**
 * Represents an interactive terminal session over SSH.
 */
interface TerminalSession {
    val closed: Flow<Unit>

    /**
     * Flow of data received from the remote terminal.
     */
    val output: Flow<ByteArray>

    /**
     * Sends data to the remote terminal.
     */
    suspend fun write(data: ByteArray)

    /**
     * Informs the remote side about terminal size changes.
     */
    suspend fun resize(columns: Int, rows: Int)

    /**
     * Closes the terminal session.
     */
    suspend fun close()
}
