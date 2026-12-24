package dev.kaiterm.shared.connection

import dev.kaiterm.shared.actions.actionCommands
import dev.kaiterm.shared.settings.objects
import dev.kaiterm.shared.settings.strings
import dev.kaiterm.shared.settings.text
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A folder path as every app stores it: slash-separated, no leading, trailing or doubled slashes, backslashes turned into slashes. */
fun normalizeFolder(value: String): String =
    value.trim().replace('\\', '/').split('/').map(String::trim).filter(String::isNotEmpty).joinToString("/")

/** The connections [uuids] name plus everything under [folders], distinct and sorted by folder then name. */
fun connectionsInSelection(uuids: Set<String>, folders: List<String>, connections: List<JsonObject>): List<JsonObject> {
    val wanted = folders.map(::normalizeFolder).filter(String::isNotBlank)
    return connections
        .filter { connection ->
            connection.text("uuid") in uuids || wanted.any { folder ->
                val path = normalizeFolder(connection.text("folder"))
                path == folder || path.startsWith("$folder/")
            }
        }
        .distinctBy { it.text("uuid") }
        .sortedWith(compareBy({ it.text("folder").lowercase() }, { it.text("name").lowercase() }))
}

/** The connections a cluster opens (every type, as the desktop app does). */
fun resolveClusterMembers(cluster: JsonObject, connections: List<JsonObject>): List<JsonObject> =
    connectionsInSelection(cluster.strings("connection_uuids").toSet(), cluster.strings("folder_paths"), connections)

/** Whether [query] (already trimmed) matches a connection's name, host, folder or type. */
fun matchesConnection(connection: JsonObject, query: String): Boolean {
    val needle = query.trim().lowercase()
    return needle.isEmpty() || listOf("name", "host", "folder", "type").any { needle in connection.text(it).lowercase() }
}

/** Whether [query] matches a cluster by name, open mode, or by one of the connections it opens. */
fun matchesCluster(cluster: JsonObject, connections: List<JsonObject>, query: String): Boolean {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return true
    if (needle in cluster.text("name").lowercase() || needle in cluster.text("open_mode").lowercase()) return true
    return resolveClusterMembers(cluster, connections).any { member -> listOf("name", "host", "folder").any { needle in member.text(it).lowercase() } }
}

private val ipHostPattern = Regex("^(?:\\d{1,3}\\.){3}\\d{1,3}$|^(?:[0-9A-Fa-f]{0,4}:){2,7}[0-9A-Fa-f]{0,4}$")

/** A host as the connection list shows it: the first of several comma-separated hosts, an IP address in full, a name without its domain. */
fun displayHost(host: String): String {
    val first = host.substringBefore(',').trim()
    return if (ipHostPattern.matches(first)) first else first.substringBefore('.')
}

/** What is wrong with a connection being saved, and which editor page shows it. */
data class ConnectionProblem(val page: String, val message: String)

/**
 * The save-time check of the connection editor, the same on every app. [secrets] are the saved secret rows (a database user can
 * come from one); [requireInlineLogin] is for opening a connection straight from the editor.
 */
fun validateConnection(connection: JsonObject, secrets: List<JsonObject>, requireInlineLogin: Boolean = false): ConnectionProblem? {
    val port = (connection["port"] as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt()
    if (connection.text("name").isBlank() || connection.text("host").isBlank() || port == null || port !in 1..65535)
        return ConnectionProblem(if (connection.text("name").isBlank()) "general" else "connection", "Enter a name, host, and valid port.")
    if (connection.text("type") == "mysql") {
        val selected = secrets.firstOrNull { it.text("uuid") == connection.text("identity_uuid") && connection.text("identity_uuid").isNotBlank() }
        if (selected?.text("user").orEmpty().ifBlank { connection.text("auth_user") }.isBlank()) return ConnectionProblem("general", "Enter a database username.")
    }
    if (connection.objects("ssh_actions").any { it.text("name").isBlank() || it.actionCommands().none { entry -> entry.command.isNotBlank() } }) {
        return ConnectionProblem("actions", "Every action needs a name and at least one command.")
    }
    if (requireInlineLogin && connection.text("identity_uuid").isBlank() && connection.text("auth_user").isBlank()) {
        return ConnectionProblem("general", "Enter a username before connecting.")
    }
    return null
}
