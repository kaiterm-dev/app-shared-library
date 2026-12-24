package dev.kaiterm.shared.database

import dev.kaiterm.shared.ssh.ConnectionParams

data class DatabaseParams(
    val host: String,
    val port: Int,
    val username: String,
    val password: String,
    val database: String,
    val tlsMode: String,
    val certificate: String?,
    val timeoutSeconds: Int,
    val ssh: ConnectionParams? = null
)
