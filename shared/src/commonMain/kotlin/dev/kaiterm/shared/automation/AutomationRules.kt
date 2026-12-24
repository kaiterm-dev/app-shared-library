package dev.kaiterm.shared.automation

import dev.kaiterm.shared.actions.actionCommands
import dev.kaiterm.shared.connection.connectionsInSelection
import dev.kaiterm.shared.connection.normalizeFolder
import dev.kaiterm.shared.settings.int
import dev.kaiterm.shared.settings.strings
import dev.kaiterm.shared.settings.text
import kotlinx.serialization.json.JsonObject

/** Save-time validation of Action Library rows, tunnels and Fleet Runbooks; returns the message to show, or null. */
fun validateActions(values: List<JsonObject>): String? = values.firstOrNull {
    it.text("name").trim().isEmpty() || it.actionCommands().none { entry -> entry.command.isNotBlank() }
}?.let { "Action Library rows need a name and at least one command." }

fun validateTunnels(values: List<JsonObject>): String? = values.firstNotNullOfOrNull(::validateTunnel)

/** What is wrong with one tunnel, or null; the same check runs when saving and when starting it. */
fun validateTunnel(tunnel: JsonObject): String? {
    val type = tunnel.text("type", "local").ifBlank { "local" }
    if (tunnel.text("name").trim().isEmpty()) return "Tunnel rows need a name."
    if (tunnel.text("connection_uuid").isEmpty()) return "Choose an SSH connection for every tunnel."
    if (tunnel.int("listen_port") !in 0..65535) return "Tunnel listen ports must be between 0 and 65535."
    if (type == "remote" && tunnel.int("listen_port") == 0) return "Remote tunnels require a listen port."
    if (type != "dynamic" && tunnel.text("target_host").trim().isEmpty()) return "Local and remote tunnels need a target host."
    if (type != "dynamic" && tunnel.int("target_port") !in 1..65535) return "Local and remote tunnels need a target port between 1 and 65535."
    val url = tunnel.text("open_url")
    if (url.isNotEmpty() && !url.matches(Regex("https?://.*", RegexOption.IGNORE_CASE))) return "Tunnel open URLs must begin with http:// or https://."
    return null
}

/** The `-L`, `-R` or `-D` argument for [tunnel]; [allocatedPort] replaces a listen port of 0 (the port picked for it). */
fun tunnelForwardingArguments(tunnel: JsonObject, allocatedPort: Int? = null): List<String> {
    val bind = tunnelBindHost(tunnel)
    val listenPort = allocatedPort ?: tunnel.int("listen_port", 0)
    require(listenPort in 1..65535) { "Tunnel listen port must be between 0 and 65535." }
    val target = "${tunnel.text("target_host")}:${tunnel.int("target_port", 0)}"
    return when (val type = tunnel.text("type").ifBlank { "local" }) {
        "dynamic" -> listOf("-D", "$bind:$listenPort")
        "remote", "local" -> {
            require(tunnel.int("target_port", 0) in 1..65535 && tunnel.text("target_host").isNotBlank()) { "${type.replaceFirstChar { it.uppercase() }} tunnel target is invalid." }
            listOf(if (type == "remote") "-R" else "-L", "$bind:$listenPort:$target")
        }
        else -> error("Unsupported tunnel type: $type")
    }
}

/** The tunnel's "open URL" with `{port}` filled in; only http and https are opened. */
fun tunnelOpenUrl(tunnel: JsonObject, port: Int): String {
    val url = tunnel.text("open_url").replace("{port}", port.toString())
    require(url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) { "Tunnel URL must begin with http:// or https://." }
    return url
}

fun validateRunbooks(values: List<JsonObject>): String? = values.firstNotNullOfOrNull { runbook ->
    when {
        runbook.text("name").isEmpty() -> "Runbooks need a name."
        runbook.strings("connection_uuids").isEmpty() && runbook.strings("folder_paths").isEmpty() -> "Choose at least one SSH host or folder for every runbook."
        runbook.text("action_uuid").isEmpty() -> "Choose an action for every runbook."
        else -> null
    }
}

/** The tunnel's bind address: `bind_host`, the legacy `listen_host`, or loopback. */
fun tunnelBindHost(tunnel: JsonObject): String = tunnel.text("bind_host").ifBlank { tunnel.text("listen_host").ifBlank { "127.0.0.1" } }

/** The SSH connections a runbook runs on: chosen uuids plus everything under its folders, distinct and sorted by folder then name. */
fun resolveRunbookTargets(runbook: JsonObject, connections: List<JsonObject>): List<JsonObject> =
    connectionsInSelection(runbook.strings("connection_uuids").toSet(), runbook.strings("folder_paths"), connections.filter { it.text("type").ifBlank { "ssh" } == "ssh" })

/** The id of the first and second line of a runbook's result rows, so every app labels hosts and steps alike. */
fun connectionLabel(connection: JsonObject): String =
    listOf(normalizeFolder(connection.text("folder")), connection.text("name").ifBlank { connection.text("host") }).filter(String::isNotBlank).joinToString("/")

/** The remote command that starts (or reattaches) a tmux or screen session, so every app persists connections the same way. */
object PersistenceCommands {
    /** The session name for a connection: `kaiterm-<connection id>-<slot>`; reconnecting reuses the name to reattach. */
    fun sessionName(connectionUuid: String, slot: String): String {
        val connection = connectionUuid.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }.take(16).ifBlank { "connection" }
        return "kaiterm-$connection-${slot.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }.take(16)}"
    }

    fun start(tool: String, name: String): String? = when (tool) {
        "tmux" -> "command -v tmux >/dev/null 2>&1 || { printf 'KaiTerm: tmux is not installed.\\n'; exit 127; }; exec tmux -L '$name' new-session -A -s '$name'"
        "screen" -> "command -v screen >/dev/null 2>&1 || { printf 'KaiTerm: screen is not installed.\\n'; exit 127; }; exec screen -xRR -S '$name'"
        else -> null
    }

    /** Keystrokes that end the session when the user closes the tab for good. */
    fun stop(tool: String, name: String): String? = when (tool) {
        "tmux" -> "\u0002:kill-session -t '$name'"
        "screen" -> "\u0001:quit"
        else -> null
    }
}
