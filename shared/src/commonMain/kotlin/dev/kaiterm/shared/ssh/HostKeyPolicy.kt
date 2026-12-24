package dev.kaiterm.shared.ssh

/**
 * How an unknown or changed SSH host key (or FTPS certificate) is treated; the values of the
 * `ssh_host_key_checking`, `sftp_host_key_checking` and `ftp_host_key_checking` settings.
 */
enum class HostKeyChecking(val value: String) {
    /** Ask about unknown keys and about changed ones. */
    Ask("ask"),
    /** Trust unknown hosts silently, refuse changed keys. */
    AcceptNew("accept-new"),
    /** Refuse unknown hosts and changed keys without asking (OpenSSH `StrictHostKeyChecking=yes`). */
    Strict("strict"),
    /** Accept anything and remember nothing. */
    Off("off");

    companion object {
        fun parse(value: String?): HostKeyChecking = when (value?.trim()?.lowercase()) {
            "accept-new", "accept_new" -> AcceptNew
            "strict", "yes" -> Strict
            "off", "no" -> Off
            else -> Ask
        }
    }
}

/** Where trusted fingerprints are kept; each platform supplies its own storage. */
interface HostKeyStorage {
    fun fingerprint(host: String, port: Int): String?
    fun save(host: String, port: Int, fingerprint: String)
}

/** Asks the user; each platform supplies its own dialog. */
interface HostKeyPrompt {
    suspend fun trustNew(host: String, port: Int, fingerprint: String): Boolean
    suspend fun trustChanged(host: String, port: Int, saved: String, presented: String): Boolean
}

/** One identity per host and port, case-insensitive, so every platform keys its store the same way. */
fun hostKeyId(host: String, port: Int) = "${host.trim().lowercase()}:$port"

/** What to do with a host key. */
enum class HostKeyDecision { Accept, AcceptAndRemember, Refuse, Ask }

/**
 * The host key decision with no I/O: [saved] is the fingerprint trusted before (or null), [presented] the one the server just
 * showed, [trustedElsewhere] whether another source (a known_hosts file) vouches for it.
 */
fun decideHostKey(saved: String?, presented: String, checking: HostKeyChecking, trustedElsewhere: Boolean = false): HostKeyDecision {
    if (checking == HostKeyChecking.Off) return HostKeyDecision.Accept
    // A known_hosts entry never overrides a different saved key: that is a changed key and must be confirmed.
    if (saved?.trim() == presented.trim() || (saved == null && trustedElsewhere)) return HostKeyDecision.Accept
    return when {
        saved == null -> when (checking) {
            HostKeyChecking.AcceptNew -> HostKeyDecision.AcceptAndRemember
            HostKeyChecking.Strict -> HostKeyDecision.Refuse
            else -> HostKeyDecision.Ask
        }
        checking == HostKeyChecking.Ask -> HostKeyDecision.Ask
        else -> HostKeyDecision.Refuse
    }
}

/**
 * The host key decision shared by every platform: a saved identical key connects silently, otherwise [checking] decides
 * between asking, trusting, and refusing. [alsoTrusted] is an extra source of trust, such as an OpenSSH known_hosts file.
 */
class HostKeyVerifier(private val storage: HostKeyStorage, private val prompt: HostKeyPrompt) {
    suspend fun verify(
        host: String,
        port: Int,
        fingerprint: String,
        checking: HostKeyChecking = HostKeyChecking.Ask,
        alsoTrusted: (String, Int, String) -> Boolean = { _, _, _ -> false }
    ): Boolean {
        val saved = storage.fingerprint(host, port)?.trim()
        val presented = fingerprint.trim()
        val accepted = when (decideHostKey(saved, presented, checking, saved == null && alsoTrusted(host, port, presented))) {
            HostKeyDecision.Accept -> return true
            HostKeyDecision.AcceptAndRemember -> true
            HostKeyDecision.Refuse -> false
            HostKeyDecision.Ask -> if (saved == null) prompt.trustNew(host, port, presented) else prompt.trustChanged(host, port, saved, presented)
        }
        if (accepted) storage.save(host, port, presented)
        return accepted
    }
}

/** An extra source of trust, such as an OpenSSH known_hosts file: whether [knownHostsFile] vouches for [fingerprint]. */
typealias KnownHostsTrust = (knownHostsFile: String, host: String, port: Int, fingerprint: String) -> Boolean

/** Connects over SSH with the host key checks wired from [params]: the target's, and the proxy-jump host's with its own settings. */
suspend fun SshBackend.connectVerified(params: ConnectionParams, verifier: HostKeyVerifier, knownHosts: KnownHostsTrust? = null): Result<SshConnection> {
    val settings = params.protocolSettings
    val hop = settings.proxyJump?.protocolSettings
    return connect(
        params,
        onProxyHostKey = { host, port, fingerprint ->
            verifier.verify(host, port, fingerprint, HostKeyChecking.parse(hop?.hostKeyChecking)) { h, p, f -> knownHosts?.invoke(hop?.knownHostsFile.orEmpty(), h, p, f) == true }
        },
        onHostKey = { host, fingerprint ->
            verifier.verify(host, params.port, fingerprint, HostKeyChecking.parse(settings.hostKeyChecking)) { h, p, f -> knownHosts?.invoke(settings.knownHostsFile, h, p, f) == true }
        }
    )
}

/** Connects for file transfer with the host key (SFTP) or certificate (FTPS) checks wired from [params]. */
suspend fun FileTransferBackend.connectVerified(params: FileTransferParams, verifier: HostKeyVerifier, knownHosts: KnownHostsTrust? = null): Result<FileTransferSession> {
    val settings = params.sshProtocolSettings
    val hop = settings.proxyJump?.protocolSettings
    val checking = if (params.protocol == FileTransferProtocol.SFTP) settings.hostKeyChecking else params.ftpSettings.hostKeyChecking
    val knownHostsFile = if (params.protocol == FileTransferProtocol.SFTP) settings.knownHostsFile else ""
    return connect(
        params,
        onProxyHostKey = { host, port, fingerprint ->
            verifier.verify(host, port, fingerprint, HostKeyChecking.parse(hop?.hostKeyChecking)) { h, p, f -> knownHosts?.invoke(hop?.knownHostsFile.orEmpty(), h, p, f) == true }
        },
        onHostKey = { host, fingerprint ->
            verifier.verify(host, params.port, fingerprint, HostKeyChecking.parse(checking)) { h, p, f -> knownHosts?.invoke(knownHostsFile, h, p, f) == true }
        }
    )
}
