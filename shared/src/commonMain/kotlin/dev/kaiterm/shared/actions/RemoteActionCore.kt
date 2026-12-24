package dev.kaiterm.shared.actions

import dev.kaiterm.shared.ssh.SshAuthentication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

fun resolveRemoteActions(globalActions: List<JsonObject>, connectionActions: List<JsonObject>): List<JsonObject> =
    (globalActions + connectionActions).distinctBy { it.text("uuid") }
        .filter { it.text("execution", "remote") == "remote" && it.bool("show_in_context_menu", true) }
        .sortedWith(compareBy({ normalizeActionFolder(it.text("folder")).lowercase() }, { it.text("name").lowercase() }))

fun normalizeActionFolder(value: String): String =
    value.trim().split('/').map(String::trim).filter(String::isNotBlank).joinToString("/")

data class StartupActionPlan(
    val remoteActions: List<JsonObject>,
    val skippedLocalCount: Int
) {
    val hasMixedExecution: Boolean get() = remoteActions.isNotEmpty() && skippedLocalCount > 0
}

fun resolveStartupActionPlan(
    globalActions: List<JsonObject>,
    connectionActions: List<JsonObject>,
    selectedActionUuids: List<String>
): StartupActionPlan {
    if (selectedActionUuids.isEmpty()) return StartupActionPlan(emptyList(), 0)
    val actionsByUuid = (globalActions + connectionActions)
        .filter { it.text("uuid").isNotBlank() }
        .distinctBy { it.text("uuid") }
        .associateBy { it.text("uuid") }
    val selected = selectedActionUuids.mapNotNull(actionsByUuid::get)
    return StartupActionPlan(
        remoteActions = selected.filter { it.text("execution", "remote") == "remote" },
        skippedLocalCount = selected.count { it.text("execution", "remote") == "local" }
    )
}

/**
 * The `{name}`, `{host}`, `{user_host}`... variables an action can use, the same on every app. [extras] add the values only some
 * apps have: identity_key_file, proxy_host / proxy_port / proxy_url, home and config_dir.
 */
fun commandVariablesFor(
    name: String, folder: String, uuid: String, type: String,
    host: String, resolvedHost: String, port: Int,
    user: String, password: String, keyPassphrase: String,
    extras: Map<String, String> = emptyMap()
): Map<String, String> = mapOf(
    "name" to name,
    "type" to type,
    "folder" to folder,
    "host" to host,
    "host_rslv" to resolvedHost,
    "port" to port.toString(),
    "identity_user" to user,
    "identity_password" to password,
    "identity_key_file" to "",
    "identity_key_passphrase" to keyPassphrase,
    "proxy_port" to "",
    "proxy_host" to "",
    "proxy_url" to "",
    "uuid" to uuid,
    "connection_path" to listOf(folder, name.ifBlank { host.ifBlank { uuid } }).filter(String::isNotBlank).joinToString("/"),
    "user_host" to if (user.isNotBlank()) "$user@$host" else host,
    "host_port" to "$host:$port",
    "home" to "",
    "config_dir" to ""
) + extras

/** [commandVariablesFor] from a saved connection and its resolved login. */
fun buildCommandVariables(
    connection: JsonObject?,
    host: String,
    port: Int,
    username: String,
    authentication: SshAuthentication?,
    resolvedHost: String = host,
    extras: Map<String, String> = emptyMap()
): Map<String, String> = commandVariablesFor(
    name = connection?.text("name").orEmpty(), folder = connection?.text("folder").orEmpty(), uuid = connection?.text("uuid").orEmpty(),
    type = connection?.text("type", "ssh") ?: "ssh", host = host, resolvedHost = resolvedHost, port = port, user = username,
    password = (authentication as? SshAuthentication.Password)?.value.orEmpty(),
    keyPassphrase = (authentication as? SshAuthentication.PublicKey)?.passphrase.orEmpty(), extras = extras
)

private val commandVariableRegex = Regex("""\{(?:(password|user|key_passphrase|key_file)\s+([^}]+)|([a-zA-Z0-9_]+))\}""", RegexOption.IGNORE_CASE)

fun expandCommandVariables(
    lines: List<String>,
    variables: Map<String, String>,
    resolveSecretPlaceholder: (field: String, slug: String) -> String
): List<String> = lines.map { line ->
    // One pass, so the text substituted for a variable is never read as a secret placeholder itself.
    commandVariableRegex.replace(line) { match ->
        val variable = match.groupValues[3]
        if (variable.isNotEmpty()) variables[variable] ?: match.value
        else resolveSecretPlaceholder(match.groupValues[1].lowercase(), match.groupValues[2].trim())
    }
}

enum class ActionCommandMode(val value: String) { Text("text"), Hidden("hidden"), Password("password") }

data class ActionCommand(val command: String, val mode: ActionCommandMode = ActionCommandMode.Text)

// Always {"command": "...", "mode": "text"|"hidden"|"password"} objects -- no plain-string entries.
fun JsonObject.actionCommands(key: String = "commands"): List<ActionCommand> =
    (this[key] as? JsonArray)?.mapNotNull { element ->
        val objectValue = element as? JsonObject ?: return@mapNotNull null
        ActionCommand(
            objectValue["command"]?.jsonPrimitive?.contentOrNull.orEmpty().trimEnd(),
            when (objectValue["mode"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
                "hidden" -> ActionCommandMode.Hidden
                "password" -> ActionCommandMode.Password
                else -> ActionCommandMode.Text
            }
        )
    }.orEmpty()

fun List<ActionCommand>.toActionCommandsJson(): JsonArray =
    JsonArray(map { entry -> buildJsonObject { put("command", entry.command); put("mode", entry.mode.value) } })

fun expandActionCommands(
    commands: List<ActionCommand>,
    variables: Map<String, String>,
    resolveSecretPlaceholder: (field: String, slug: String) -> String
): List<ActionCommand> = commands.map { entry ->
    entry.copy(command = expandCommandVariables(listOf(entry.command), variables, resolveSecretPlaceholder).single())
}

// '#', '$', '>' and '%' end a shell prompt, even when the prompt is nothing else ("$ ").
private val shellPromptRegex = Regex("""(?:#|\$|>|%)\s*$""")
// Deliberately broad: any line mentioning a password or passphrase and containing a colon.
private val passwordPromptRegex = Regex("""(?i)^.*(?:password|passphrase).*:""")
private val confirmationPromptRegex = Regex("""(?i)(yes/no|\[y/n\])\??\s*$""")

enum class ActionPromptType(val label: String) {
    Shell("shell prompt"),
    Password("password or passphrase prompt"),
    Confirmation("confirmation prompt")
}

/** The "Hide KaiTerm commands from shell history" setting; each app keeps it in step with its saved settings. */
object HistoryHiding {
    var enabled = true
}

/**
 * Prefixes a line KaiTerm types so the shell leaves it out of its history. bash and zsh skip a line starting with a space once
 * ignorespace / HIST_IGNORE_SPACE is on, so the prefix switches that on first. bash then drops that first line itself; zsh and
 * bash 3 keep it once per session.
 */
fun hiddenFromHistory(line: String): String = if (!HistoryHiding.enabled) line else
    " [ -n \"\$BASH_VERSION\" ] && { case \$HISTCONTROL in *ignore[sb]*) ;; *) HISTCONTROL=ignorespace:\$HISTCONTROL; history -d \$HISTCMD;; esac; }; " +
        "[ -n \"\$ZSH_VERSION\" ] && setopt HIST_IGNORE_SPACE; $line"

fun isShellPrompt(line: String): Boolean = shellPromptRegex.containsMatchIn(line)

fun detectActionPrompt(line: String): ActionPromptType? = when {
    isShellPrompt(line) -> ActionPromptType.Shell
    passwordPromptRegex.containsMatchIn(line) -> ActionPromptType.Password
    confirmationPromptRegex.containsMatchIn(line) -> ActionPromptType.Confirmation
    else -> null
}

data class RemoteActionRunResult(
    val exitCode: Int,
    val output: String,
    val failedCommand: String = "",
    val error: String = ""
)

private fun JsonObject.text(key: String, default: String = "") = this[key]?.jsonPrimitive?.contentOrNull ?: default
private fun JsonObject.bool(key: String, default: Boolean = false) = this[key]?.jsonPrimitive?.booleanOrNull ?: default
