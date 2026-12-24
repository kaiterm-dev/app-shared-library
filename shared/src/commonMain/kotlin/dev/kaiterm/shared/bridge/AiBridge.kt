@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.kaiterm.shared.bridge

import dev.kaiterm.shared.ai.AI_ENVIRONMENT_DISCOVERY_COMMAND
import dev.kaiterm.shared.ai.AI_MOBILE_PROVIDERS
import dev.kaiterm.shared.ai.AiChatSession
import dev.kaiterm.shared.ai.AiCommandCapture
import dev.kaiterm.shared.ai.AiTransport
import dev.kaiterm.shared.ai.aiModelsRequest
import dev.kaiterm.shared.ai.aiResponseError
import dev.kaiterm.shared.ai.addConnectionAiMemory
import dev.kaiterm.shared.ai.formatAiTerminalSelection
import dev.kaiterm.shared.ai.nonInteractiveAiCommand
import dev.kaiterm.shared.ai.parseAiModels
import dev.kaiterm.shared.ai.redactSensitiveAiText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.uuid.Uuid

/** HTTP for an AI chat as plain strings, so Swift can implement it with URLSession. */
interface AiTextTransport {
    /** Posts [body] (JSON text) and returns the response body (JSON text); a failure throws with a message the user can read. */
    @Throws(Exception::class)
    suspend fun post(url: String, headers: Map<String, String>, body: String, timeoutMs: Int, providerName: String): String
    fun cancel()
}

private class TextTransportAdapter(private val text: AiTextTransport) : AiTransport {
    override suspend fun postJson(url: String, headers: Map<String, String>, body: JsonObject, timeoutMs: Int, providerName: String): JsonObject =
        Json.parseToJsonElement(text.post(url, headers, body.toString(), timeoutMs, providerName)).jsonObject
    override fun cancel() = text.cancel()
}

/** The AI assistant for iOS: the same chat session the other apps run, with every JSON value passed as text. */
object AiBridge {
    val environmentDiscoveryCommand: String = AI_ENVIRONMENT_DISCOVERY_COMMAND

    /** Throws when the configuration can't be used on a phone (no model, no key, a local-only provider). */
    @Throws(Exception::class)
    fun createSession(
        configurationJson: String, apiKey: String, connectionJson: String,
        discoveryOutput: String, discoveryOk: Boolean, transport: AiTextTransport
    ): AiChatSession = AiChatSession(
        Json.parseToJsonElement(configurationJson).jsonObject, apiKey, Json.parseToJsonElement(connectionJson).jsonObject,
        discoveryOutput, discoveryOk, TextTransportAdapter(transport), { Uuid.random().toString() }, AI_MOBILE_PROVIDERS
    )

    fun nonInteractiveCommand(command: String): String = nonInteractiveAiCommand(command)

    /** A command to run in the shell with its output and exit status captured; [id] is unique per command. */
    fun captureCommand(command: String, id: String): AiCommandCapture = AiCommandCapture(command, id)
    fun redact(text: String): String = redactSensitiveAiText(text)
    fun terminalSelectionContext(selection: String): String = formatAiTerminalSelection(selection)

    /** [documentJson] with [text] added to the connection's saved AI memories; the new document as JSON. */
    @Throws(Exception::class)
    fun addMemory(documentJson: String, connectionUuid: String, text: String, nowIso: String): String =
        addConnectionAiMemory(Json.parseToJsonElement(documentJson).jsonObject, connectionUuid, text, nowIso) { Uuid.random().toString() }.toString()

    /** The request that lists a provider's models: its url, headers and display name. */
    @Throws(Exception::class)
    fun modelsRequest(provider: String, apiKey: String, accountId: String) = aiModelsRequest(provider, apiKey, accountId)

    /** The readable message in a provider's error response body. */
    fun responseError(body: String, fallback: String): String = aiResponseError(body, fallback)

    fun parseModels(provider: String, bodyJson: String): List<String> = parseAiModels(provider, Json.parseToJsonElement(bodyJson).jsonObject)
}
