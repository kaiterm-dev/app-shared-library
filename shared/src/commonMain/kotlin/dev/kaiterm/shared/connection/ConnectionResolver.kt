package dev.kaiterm.shared.connection

import dev.kaiterm.shared.database.DatabaseParams
import dev.kaiterm.shared.settings.wholeNumber
import dev.kaiterm.shared.ssh.ConnectionParams
import dev.kaiterm.shared.ssh.FileTransferParams
import dev.kaiterm.shared.ssh.FileTransferProtocol
import dev.kaiterm.shared.ssh.FtpProtocolSettings
import dev.kaiterm.shared.ssh.HostKeyChecking
import dev.kaiterm.shared.ssh.ParsedSshOptions
import dev.kaiterm.shared.ssh.SshAuthentication
import dev.kaiterm.shared.ssh.SshProtocolSettings
import dev.kaiterm.shared.ssh.SshProxyJump
import dev.kaiterm.shared.ssh.dedicatedSshOptions
import dev.kaiterm.shared.ssh.parseSshOptions
import dev.kaiterm.shared.secrets.findSecretBySlug
import dev.kaiterm.shared.settings.bool
import dev.kaiterm.shared.settings.int
import dev.kaiterm.shared.settings.objects
import dev.kaiterm.shared.settings.staggerMillis
import dev.kaiterm.shared.settings.strings
import dev.kaiterm.shared.settings.text
import dev.kaiterm.shared.sync.DefaultSettings
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** How an unknown or changed host key is treated for one connection, and which OpenSSH known_hosts file also vouches for keys. */
data class HostTrust(val checking: HostKeyChecking = HostKeyChecking.Ask, val knownHostsFile: String = "")

/** A connection turned into what the SSH, file-transfer and database clients take, plus how to treat its host keys. */
data class ResolvedConnection(
    val terminalParams: ConnectionParams? = null,
    val fileTransferParams: FileTransferParams? = null,
    val databaseParams: DatabaseParams? = null,
    /** OpenSSH options the built-in client can't apply; worth showing to the user. */
    val warnings: List<String> = emptyList(),
    val warningConfiguration: List<String> = emptyList(),
    val trust: HostTrust = HostTrust(),
    /** The proxy-jump host's own trust settings. */
    val proxyTrust: HostTrust = HostTrust()
)

/**
 * Turns a saved connection into client parameters: the one place that knows how settings, secrets, proxy jumps, host
 * failover settings combine, so Android and the desktop app can't drift apart.
 *
 * [materialize] reads a secret value (plain text, or decrypted on demand). Throws [IllegalArgumentException] or
 * [IllegalStateException] with a user-readable message when the connection can't be opened.
 */
class ConnectionResolver(
    document: JsonObject,
    private val materialize: (JsonElement?) -> String = ::plainSecret,
    /** Connect through an SSH agent when a connection has a user but no password or key (desktop); false requires a credential (mobile). */
    private val agentFallback: Boolean = false
) {
    private val config = document["config"] as? JsonObject ?: JsonObject(emptyMap())
    private val connections = document.objects("connections")
    private val secrets = config.objects("encrypted_entities")
    private val defaults = JsonObject((DefaultSettings.document["config"] as JsonObject) + RESOLVER_DEFAULTS)

    fun resolve(connection: JsonObject): ResolvedConnection {
        val type = connection.text("type").ifBlank { "ssh" }.lowercase()
        val hosts = connectionHosts(connection.text("host"))
        val host = hosts.firstOrNull().orEmpty()
        val port = connection["port"].wholeNumber() ?: when (type) { "ftp" -> 21; "mysql" -> 3306; else -> 22 }
        require(host.isNotBlank()) { "This connection has no host." }
        require(port in 1..65535) { "This connection has an invalid port." }
        val effective = effective(connection, type)
        val probe = effective.bool("probe_connection_port")
        val probeTimeout = effective.int("probe_connection_timeout", 5)
        return when (type) {
            "ssh" -> resolveSsh(connection, effective, host, hosts, port, probe, probeTimeout)
            "sftp" -> resolveSftp(connection, effective, host, hosts, port, probe, probeTimeout)
            "ftp" -> resolveFtp(connection, effective, host, hosts, port, probe, probeTimeout)
            "mysql" -> resolveDatabase(connection, effective, host, port)
            else -> error("Connection type \"$type\" is not supported.")
        }
    }

    /** A connection's settings: its own when it overrides the globals, else the global ones, over the shipped defaults. */
    private fun effective(connection: JsonObject, type: String): JsonObject {
        val source = if (connection.bool("override_globals")) connection else config
        val merged = JsonObject(defaults + source)
        return merged
    }

    private fun resolveSsh(connection: JsonObject, effective: JsonObject, host: String, hosts: List<String>, port: Int, probe: Boolean, probeTimeout: Int): ResolvedConnection {
        val (user, authentication) = sshAuthentication(connection)
        val parsed = parseSshOptions(effective.strings("ssh_additional_options").map(String::trim).filter(String::isNotBlank))
        val proxy = proxyJump(connection.text("ssh_proxy_jump"), connection.text("_resolved_ssh_proxy_jump_host"))
        val trust = trust(effective, "ssh", parsed)
        val params = ConnectionParams(
            host = host, port = port, username = user, authentication = authentication,
            protocolSettings = SshProtocolSettings(
                timeoutSeconds = timeout(effective, "ssh_timeout"),
                compression = effective.bool("ssh_compression"),
                forceSelectedAuthentication = effective.bool("ssh_force_selected_authentication"),
                persistence = connection.text("ssh_persistence").takeIf { it == "tmux" || it == "screen" } ?: "none",
                sshOptions = parsed.options + dedicatedSshOptions(effective, "ssh"),
                proxyJump = proxy?.jump,
                hostKeyChecking = trust.checking.value, knownHostsFile = trust.knownHostsFile
            ),
            hosts = hosts, probeConnectionPort = probe, probeTimeoutSeconds = probeTimeout, probeStaggerMillis = config.staggerMillis()
        )
        return ResolvedConnection(terminalParams = params, warnings = parsed.ignored + proxy?.warnings.orEmpty(), warningConfiguration = parsed.ignoredConfiguration + proxy?.warningConfiguration.orEmpty(),
            trust = trust, proxyTrust = proxy?.trust ?: HostTrust())
    }

    private fun resolveSftp(connection: JsonObject, effective: JsonObject, host: String, hosts: List<String>, port: Int, probe: Boolean, probeTimeout: Int): ResolvedConnection {
        val (user, authentication) = sshAuthentication(connection)
        val parsed = parseSshOptions(effective.strings("sftp_additional_options").map(String::trim).filter(String::isNotBlank))
        val proxy = proxyJump(connection.text("sftp_proxy_jump"), connection.text("_resolved_sftp_proxy_jump_host"))
        val trust = trust(effective, "sftp", parsed)
        val params = FileTransferParams(
            protocol = FileTransferProtocol.SFTP, host = host, port = port, username = user, authentication = authentication,
            sshProtocolSettings = SshProtocolSettings(
                timeoutSeconds = timeout(effective, "sftp_timeout"),
                compression = effective.bool("sftp_compression"),
                forceSelectedAuthentication = effective.bool("sftp_force_selected_authentication"),
                sshOptions = parsed.options + dedicatedSshOptions(effective, "sftp"),
                proxyJump = proxy?.jump,
                hostKeyChecking = trust.checking.value, knownHostsFile = trust.knownHostsFile
            ),
            hosts = hosts, probeConnectionPort = probe, probeTimeoutSeconds = probeTimeout, probeStaggerMillis = config.staggerMillis()
        )
        return ResolvedConnection(fileTransferParams = params, warnings = parsed.ignored + proxy?.warnings.orEmpty(), warningConfiguration = parsed.ignoredConfiguration + proxy?.warningConfiguration.orEmpty(),
            trust = trust, proxyTrust = proxy?.trust ?: HostTrust())
    }

    private fun resolveFtp(connection: JsonObject, effective: JsonObject, host: String, hosts: List<String>, port: Int, probe: Boolean, probeTimeout: Int): ResolvedConnection {
        val (user, password) = ftpAuthentication(connection)
        val params = FileTransferParams(
            protocol = FileTransferProtocol.FTP, host = host, port = port, username = user, password = password,
            ftpSettings = FtpProtocolSettings(
                active = effective.bool("ftp_active"), passive = effective.bool("ftp_passive"),
                trace = effective.bool("ftp_trace"), verbose = effective.bool("ftp_verbose"),
                timeoutSeconds = 30, tls = effective.text("ftp_tls").ifBlank { "auto" },
                hostKeyChecking = HostKeyChecking.parse(effective.text("ftp_host_key_checking")).value
            ),
            hosts = hosts, probeConnectionPort = probe, probeTimeoutSeconds = probeTimeout, probeStaggerMillis = config.staggerMillis()
        )
        return ResolvedConnection(fileTransferParams = params, trust = HostTrust(HostKeyChecking.parse(effective.text("ftp_host_key_checking"))))
    }

    private fun resolveDatabase(connection: JsonObject, effective: JsonObject, host: String, port: Int): ResolvedConnection {
        val identity = connection.text("identity_uuid").takeIf(String::isNotBlank)?.let { uuid ->
            secrets.firstOrNull { it.text("uuid") == uuid } ?: error("The saved database secret was not found.")
        }
        require(identity == null || identity.text("type") in setOf("password", "login_password")) { "MySQL requires a password or login password secret." }
        val username = if (identity?.text("type") == "login_password") identity.text("user") else connection.text("auth_user")
        require(username.isNotBlank()) { "Enter a database username." }
        val certificate = effective.text("database_tls_certificate").takeIf(String::isNotBlank)?.let { uuid ->
            val secret = secrets.firstOrNull { it.text("uuid") == uuid && it.text("type") == "tls_certificate" } ?: error("The selected TLS certificate is no longer available.")
            secret.text("public_key").also { require(it.isNotBlank()) { "The selected TLS certificate is empty." } }
        }
        var route: ResolvedConnection? = null
        if (connection.text("database_route") == "ssh") {
            val profile = connections.firstOrNull { it.text("uuid") == connection.text("database_ssh_profile") && it.text("type").ifBlank { "ssh" } == "ssh" }
                ?: error("The selected SSH connection is no longer available.")
            // The tunnel is only a transport: never keep a tmux/screen session open on it.
            route = resolve(JsonObject(profile + ("ssh_persistence" to JsonPrimitive("none"))))
        }
        val params = DatabaseParams(
            host, port, username, materialize(identity?.get("password") ?: connection["auth_password"]), connection.text("database_name"),
            effective.text("database_tls_mode").takeIf { it in setOf("disabled", "trust", "verify") } ?: "verify",
            certificate, effective.int("database_timeout", 30).coerceAtLeast(1), route?.terminalParams
        )
        return ResolvedConnection(databaseParams = params, trust = route?.trust ?: HostTrust(), proxyTrust = route?.proxyTrust ?: HostTrust(),
            warnings = route?.warnings.orEmpty(), warningConfiguration = route?.warningConfiguration.orEmpty())
    }

    private class ProxyResolution(val jump: SshProxyJump, val warnings: List<String>, val warningConfiguration: List<String>, val trust: HostTrust)

    private fun proxyJump(uuid: String, resolvedHost: String): ProxyResolution? {
        if (uuid.isBlank()) return null
        val proxy = connections.firstOrNull { it.text("uuid") == uuid } ?: error("The SSH proxy jump connection was not found.")
        require(proxy.text("type").ifBlank { "ssh" } == "ssh") { "SSH proxy jump must point to an SSH connection." }
        val hosts = connectionHosts(resolvedHost.ifBlank { proxy.text("host") })
        val host = hosts.firstOrNull().orEmpty()
        val port = proxy["port"].wholeNumber() ?: 22
        require(host.isNotBlank()) { "The SSH proxy jump connection has no host." }
        require(port in 1..65535) { "The SSH proxy jump connection has an invalid port." }
        val (user, authentication) = sshAuthentication(proxy)
        val effective = effective(proxy, "ssh")
        val parsed = parseSshOptions(effective.strings("ssh_additional_options").map(String::trim).filter(String::isNotBlank))
        val hopTrust = trust(effective, "ssh", parsed)
        val jump = SshProxyJump(
            host = host, port = port, username = user, authentication = authentication,
            protocolSettings = SshProtocolSettings(
                hostKeyChecking = hopTrust.checking.value, knownHostsFile = hopTrust.knownHostsFile,
                timeoutSeconds = timeout(effective, "ssh_timeout"),
                compression = effective.bool("ssh_compression"),
                forceSelectedAuthentication = effective.bool("ssh_force_selected_authentication"),
                sshOptions = parsed.options + dedicatedSshOptions(effective, "ssh")
            ),
            hosts = hosts
        )
        return ProxyResolution(jump, parsed.ignored.map { "Proxy jump: $it" }, parsed.ignoredConfiguration.map { "proxy:$it" }, hopTrust)
    }

    /** The dedicated settings win over what the OpenSSH-style additional options said. */
    private fun trust(effective: JsonObject, prefix: String, parsed: ParsedSshOptions) = HostTrust(
        checking = effective.text("${prefix}_host_key_checking").takeIf(String::isNotBlank)?.let(HostKeyChecking::parse) ?: parsed.hostKeyChecking ?: HostKeyChecking.Ask,
        knownHostsFile = effective.text("${prefix}_known_hosts_file").ifBlank { parsed.knownHostsFile.orEmpty() }
    )

    private fun timeout(effective: JsonObject, key: String): Int = effective.int(key, 30).takeIf { it > 0 }?.coerceAtMost(3600) ?: 30

    private fun JsonObject.trimmedText(key: String): String = text(key).trim()

    private fun sshAuthentication(connection: JsonObject): Pair<String, SshAuthentication> {
        val identityUuid = connection.text("identity_uuid")
        if (identityUuid.isNotBlank()) {
            val identity = secrets.firstOrNull { it.text("uuid") == identityUuid } ?: error("The saved secret used by this connection was not found.")
            return when (identity.text("type").ifBlank { "password" }) {
                "login_password" -> {
                    val username = identity.trimmedText("user")
                    val password = materialize(identity["password"])
                    require(username.isNotBlank()) { "The saved login password has no username." }
                    require(password.isNotEmpty()) { "The saved login password is empty." }
                    username to SshAuthentication.Password(password)
                }
                "login_key" -> {
                    val username = identity.trimmedText("user")
                    val privateKey = materialize(identity["private_key"])
                    require(username.isNotBlank()) { "The saved login key has no username." }
                    require(privateKey.isNotBlank()) { "The saved login key has no private key." }
                    username to SshAuthentication.PublicKey(privateKey, materialize(identity["key_passphrase"]).ifBlank { null })
                }
                "password" -> {
                    val username = connection.trimmedText("auth_user")
                    val password = materialize(identity["password"])
                    require(username.isNotBlank()) { "Password secrets need a username on the connection before they can be used for SSH." }
                    require(password.isNotEmpty()) { "The saved password is empty." }
                    username to SshAuthentication.Password(password)
                }
                "ssh_agent" -> {
                    val username = identity.text("user").ifBlank { connection.text("auth_user") }.trim()
                    require(username.isNotBlank()) { "The SSH agent identity needs a username on the secret or connection." }
                    username to SshAuthentication.Agent(publicKey = identity.text("public_key"), fingerprint = identity.text("agent_fingerprint"))
                }
                else -> error("This saved secret type is not supported for SSH.")
            }
        }
        val username = connection.trimmedText("auth_user")
        require(username.isNotBlank()) { "This connection has no username." }
        val privateKey = materialize(connection["auth_private_key"])
        if (privateKey.isNotBlank()) return username to SshAuthentication.PublicKey(privateKey, materialize(connection["auth_key_passphrase"]).ifBlank { null })
        val password = materialize(connection["auth_password"])
        if (password.isNotEmpty()) return username to SshAuthentication.Password(password)
        require(agentFallback) { "This connection has no password or private key." }
        return username to SshAuthentication.Agent()
    }

    /** FTP login; a connection with no username signs in anonymously. */
    private fun ftpAuthentication(connection: JsonObject): Pair<String, String> {
        val identityUuid = connection.text("identity_uuid")
        if (identityUuid.isNotBlank()) {
            val identity = secrets.firstOrNull { it.text("uuid") == identityUuid } ?: error("The saved secret used by this connection was not found.")
            return when (identity.text("type").ifBlank { "password" }) {
                "login_password" -> {
                    val username = identity.trimmedText("user")
                    val password = materialize(identity["password"])
                    require(username.isNotBlank()) { "The saved login password has no username." }
                    require(password.isNotEmpty()) { "The saved login password is empty." }
                    username to password
                }
                "password" -> {
                    val username = connection.trimmedText("auth_user")
                    val password = materialize(identity["password"])
                    require(username.isNotBlank()) { "Password secrets need a username on the connection before they can be used for FTP." }
                    require(password.isNotEmpty()) { "The saved password is empty." }
                    username to password
                }
                else -> error("This saved secret type is not supported for FTP.")
            }
        }
        val username = connection.trimmedText("auth_user")
        if (username.isBlank()) return "anonymous" to "kaiterm@"
        return username to materialize(connection["auth_password"])
    }

    private fun connectionHosts(value: String) = value.split(',').map(String::trim).filter(String::isNotBlank)

    /** Reads `{password slug}`-style placeholders: a missing or duplicated slug is an error, never an empty value. */
    fun secretPlaceholder(field: String, slug: String): String {
        val secret = findSecretBySlug(secrets, slug)
        return when (field.lowercase()) {
            "user" -> secret.text("user")
            "password" -> materialize(secret["password"])
            "key_passphrase" -> materialize(secret["key_passphrase"])
            else -> error("{$field $slug} isn't available here.")
        }
    }

    companion object {
        /** Settings the clients read that aren't part of the synced defaults (adding them there would change every account's sync hash). */
        private val RESOLVER_DEFAULTS = JsonObject(mapOf(
            "ssh_keepalive_interval" to JsonPrimitive(30), "ssh_keepalive_count" to JsonPrimitive(3),
            "sftp_keepalive_interval" to JsonPrimitive(30), "sftp_keepalive_count" to JsonPrimitive(3)
        ))

        fun plainSecret(value: JsonElement?): String = (value as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content.orEmpty()
    }
}
