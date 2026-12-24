@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.kaiterm.shared.bridge

import dev.kaiterm.shared.settings.wholeNumber
import dev.kaiterm.shared.automation.FleetRun
import dev.kaiterm.shared.actions.ActionCommand
import dev.kaiterm.shared.actions.cleanActionOutput
import dev.kaiterm.shared.actions.expandActionCommands
import dev.kaiterm.shared.actions.commandVariablesFor
import dev.kaiterm.shared.automation.PersistenceCommands
import dev.kaiterm.shared.automation.connectionLabel
import dev.kaiterm.shared.automation.resolveRunbookTargets
import dev.kaiterm.shared.automation.validateActions
import dev.kaiterm.shared.automation.validateRunbooks
import dev.kaiterm.shared.automation.validateTunnels
import dev.kaiterm.shared.connection.ConnectionProblem
import dev.kaiterm.shared.connection.ConnectionResolver
import dev.kaiterm.shared.connection.ResolvedConnection
import dev.kaiterm.shared.connection.displayHost
import dev.kaiterm.shared.connection.matchesCluster
import dev.kaiterm.shared.connection.matchesConnection
import dev.kaiterm.shared.connection.normalizeFolder
import dev.kaiterm.shared.connection.resolveClusterMembers
import dev.kaiterm.shared.ai.TerminalSelection
import dev.kaiterm.shared.ai.limitTerminalSelection
import dev.kaiterm.shared.connection.validateConnection
import dev.kaiterm.shared.secrets.slugifySecret
import dev.kaiterm.shared.secrets.uniqueSecretSlug
import dev.kaiterm.shared.secrets.validateSecrets
import dev.kaiterm.shared.settings.objects
import dev.kaiterm.shared.settings.staggerMillis
import dev.kaiterm.shared.settings.text
import dev.kaiterm.shared.ssh.HostKeyChecking
import dev.kaiterm.shared.ssh.HostKeyDecision
import dev.kaiterm.shared.ssh.decideHostKey
import dev.kaiterm.shared.sync.CONNECTIONS_CSV_TEMPLATE
import dev.kaiterm.shared.sync.CryptoPlatform
import dev.kaiterm.shared.sync.DefaultSettings
import dev.kaiterm.shared.sync.SyncCipher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Everything iOS needs from the shared workspace logic, with JSON passed as text: resolving a saved connection, command variables,
 * secrets, validation, Standard limits, folders and clusters, search, defaults and persistence. The Swift app keeps no copy of any of it.
 */
class WorkspaceBridge(
    private val secrets: LocalSecrets,
    crypto: CryptoPlatform,
    /** The sync passphrase, for secrets that arrived in their portable form. */
    private val passphrase: () -> String?
) {
    private val cipher = SyncCipher(crypto)

    private fun materialize(value: JsonElement?): String = when {
        value is JsonObject && value["__kaiterm_local_secret"]?.jsonPrimitive?.booleanOrNull == true -> secrets.decrypt(value.toString())
        value is JsonObject && value["__kaiterm_secret"]?.jsonPrimitive?.booleanOrNull == true -> passphrase()?.let { cipher.decryptSecret(value, it) }.orEmpty()
        value is JsonPrimitive && value !is JsonNull -> value.content
        else -> ""
    }

    private fun parse(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
    private fun parseArray(text: String): List<JsonObject> = Json.parseToJsonElement(text).jsonArray.mapNotNull { it as? JsonObject }
    private fun array(values: List<JsonObject>) = JsonArray(values).toString()

    // ---- connections ----

    /** The parameters for [connectionJson]; throws a user-readable message when it can't be opened. A phone has no SSH agent. */
    @Throws(Exception::class)
    fun resolveConnection(documentJson: String, connectionJson: String): ResolvedConnection =
        ConnectionResolver(parse(documentJson), ::materialize, agentFallback = false).resolve(parse(connectionJson))

    /** [commands] with `{name}`, `{host}`... variables and `{password slug}` placeholders filled in; a missing or ambiguous slug throws. */
    @Throws(Exception::class)
    fun expandCommands(documentJson: String, connectionJson: String, resolvedHost: String, commands: List<ActionCommand>): List<ActionCommand> {
        val document = parse(documentJson)
        val connection = parse(connectionJson)
        val resolver = ConnectionResolver(document, ::materialize, agentFallback = false)
        val resolved = runCatching { resolver.resolve(connection) }.getOrNull()
        val params = resolved?.terminalParams
        val authentication = params?.authentication
        val host = connection.text("host").substringBefore(',').trim()
        val variables = commandVariablesFor(
            name = connection.text("name"), folder = connection.text("folder"), uuid = connection.text("uuid"), type = connection.text("type", "ssh"),
            host = host, resolvedHost = resolvedHost.ifBlank { host }, port = params?.port ?: connection["port"].wholeNumber() ?: 22,
            user = params?.username ?: connection.text("auth_user"),
            password = (authentication as? dev.kaiterm.shared.ssh.SshAuthentication.Password)?.value.orEmpty(),
            keyPassphrase = (authentication as? dev.kaiterm.shared.ssh.SshAuthentication.PublicKey)?.passphrase.orEmpty()
        )
        return expandActionCommands(commands, variables) { field, slug -> resolver.secretPlaceholder(field, slug) }
    }

    @Throws(Exception::class)
    fun validateConnection(connectionJson: String, secretsJson: String, requireInlineLogin: Boolean): ConnectionProblem? =
        validateConnection(parse(connectionJson), parseArray(secretsJson), requireInlineLogin)

    // ---- secrets ----

    fun secretSlug(label: String, usedSlugsJson: String): String =
        uniqueSecretSlug(slugifySecret(label), Json.parseToJsonElement(usedSlugsJson).jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }.toSet())

    /** What is wrong with the secret rows (JSON array), or null. */
    @Throws(Exception::class)
    fun validateSecretRows(secretsJson: String): String? = validateSecrets(parseArray(secretsJson))

    // ---- automation ----

    /** [kind] is `actions`, `tunnels` or `runbooks`; returns what is wrong with the rows (JSON array), or null. */
    @Throws(Exception::class)
    fun validateAutomation(kind: String, rowsJson: String): String? = parseArray(rowsJson).let {
        when (kind) { "actions" -> validateActions(it); "tunnels" -> validateTunnels(it); "runbooks" -> validateRunbooks(it); else -> null }
    }

    // ---- folders, clusters, search ----

    fun normalizeFolderPath(value: String): String = normalizeFolder(value)
    fun displayHostName(host: String): String = displayHost(host)
    fun connectionLabelText(connectionJson: String): String = connectionLabel(parse(connectionJson))

    @Throws(Exception::class)
    fun runbookTargets(runbookJson: String, connectionsJson: String): String = array(resolveRunbookTargets(parse(runbookJson), parseArray(connectionsJson)))

    @Throws(Exception::class)
    fun clusterMembers(clusterJson: String, connectionsJson: String): String = array(resolveClusterMembers(parse(clusterJson), parseArray(connectionsJson)))

    @Throws(Exception::class)
    fun connectionMatches(connectionJson: String, query: String): Boolean = matchesConnection(parse(connectionJson), query)

    @Throws(Exception::class)
    fun clusterMatches(clusterJson: String, connectionsJson: String, query: String): Boolean = matchesCluster(parse(clusterJson), parseArray(connectionsJson), query)

    // ---- defaults, persistence, odds and ends ----

    fun defaultDocument(): String = defaultDocumentJson()

    @Throws(Exception::class)
    fun withDefaults(documentJson: String): String = DefaultSettings.withDefaults(parse(documentJson)).toString()

    fun persistenceStart(tool: String, name: String): String? = PersistenceCommands.start(tool, name)
    fun persistenceStop(tool: String, name: String): String? = PersistenceCommands.stop(tool, name)
    fun persistenceSessionName(connectionUuid: String, slot: String): String = PersistenceCommands.sessionName(connectionUuid, slot)

    @Throws(Exception::class)
    fun staggerMillisFor(configJson: String): Long = parse(configJson).staggerMillis()

    val csvTemplate: String get() = CONNECTIONS_CSV_TEMPLATE

    fun cleanOutput(output: String, commands: List<String>): String = cleanActionOutput(output, commands)

    fun limitSelection(value: String): TerminalSelection = limitTerminalSelection(value)

    /** One of `accept`, `acceptAndRemember`, `refuse`, `ask`: what to do with a host key. */
    fun hostKeyDecision(saved: String?, presented: String, checking: String): String = when (decideHostKey(saved, presented, HostKeyChecking.parse(checking))) {
        HostKeyDecision.Accept -> "accept"
        HostKeyDecision.AcceptAndRemember -> "acceptAndRemember"
        HostKeyDecision.Refuse -> "refuse"
        HostKeyDecision.Ask -> "ask"
    }

    /** The saved rows of [key] in [documentJson] as a JSON array text (for callers that only hold the document). */
    @Throws(Exception::class)
    fun rows(documentJson: String, key: String): String = array(parse(documentJson).objects(key))

    fun fleetSummary(statuses: List<String>): String = FleetRun.summary(statuses)
    fun fleetAggregate(statuses: List<String>): String = FleetRun.aggregate(statuses)
    val fleetHostNotConnected: String get() = FleetRun.HOST_NOT_CONNECTED
    val fleetEarlierActionFailed: String get() = FleetRun.EARLIER_ACTION_FAILED
    val fleetCancelled: String get() = FleetRun.CANCELLED
    fun fleetValidationMessage(noTargets: Boolean): String = FleetRun.validationMessage(noTargets)
}

/** The default settings document as JSON, for a caller that runs before a [WorkspaceBridge] can be created. */
fun defaultDocumentJson(): String = DefaultSettings.document.toString()
