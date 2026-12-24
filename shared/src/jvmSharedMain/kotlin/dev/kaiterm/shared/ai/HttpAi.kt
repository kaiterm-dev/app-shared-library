package dev.kaiterm.shared.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** The HTTP side of an AI chat for Android and the desktop app, so both fail, time out and stop the same way. */
class HttpAiTransport : AiTransport {
    private val active = AtomicReference<HttpURLConnection?>(null)
    private val stopRequested = AtomicBoolean(false)

    override suspend fun postJson(url: String, headers: Map<String, String>, body: JsonObject, timeoutMs: Int, providerName: String): JsonObject =
        withContext(Dispatchers.IO) {
            val connection = URI.create(url).toURL().openConnection() as HttpURLConnection
            active.set(connection)
            try {
                connection.connectTimeout = 15_000
                connection.readTimeout = timeoutMs
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("Content-Type", "application/json")
                headers.forEach(connection::setRequestProperty)
                val started = System.nanoTime()
                var sentAfterMs = -1L
                val status = try {
                    OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
                    sentAfterMs = (System.nanoTime() - started) / 1_000_000
                    connection.responseCode
                } catch (error: SocketTimeoutException) {
                    throw IllegalStateException(timeoutMessage(providerName, sentAfterMs, (System.nanoTime() - started) / 1_000_000), error)
                } catch (error: IOException) {
                    if (stopRequested.getAndSet(false)) throw IllegalStateException("Stopped by user.", error)
                    throw IllegalStateException("Could not complete the $providerName request: ${error.message}", error)
                }
                val text = (if (status in 200..299) connection.inputStream else connection.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (status !in 200..299) throw IllegalStateException(aiResponseError(text, "$providerName request failed with status $status."))
                Json.parseToJsonElement(text).jsonObject
            } finally {
                active.set(null)
                stopRequested.set(false)
            }
        }

    override fun cancel() {
        val connection = active.get() ?: return
        stopRequested.set(true)
        connection.disconnect()
    }
}

/** The models an OpenAI, xAI, Gemini, NVIDIA, Groq or Cloudflare key can use; [provider] "ollama" lists its models locally instead. */
suspend fun fetchAiModels(provider: String, apiKey: String, accountId: String = ""): List<String> = withContext(Dispatchers.IO) {
    val request = aiModelsRequest(provider, apiKey, accountId)
    val connection = URI.create(request.url).toURL().openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 15_000
        connection.readTimeout = AI_MODELS_REQUEST_TIMEOUT_MS
        connection.setRequestProperty("Accept", "application/json")
        request.headers.forEach(connection::setRequestProperty)
        val status = try {
            connection.responseCode
        } catch (error: SocketTimeoutException) {
            throw IllegalStateException("The ${request.providerName} model request timed out after ${AI_MODELS_REQUEST_TIMEOUT_MS / 1000} seconds.", error)
        } catch (error: IOException) {
            throw IllegalStateException("Could not load ${request.providerName} models: ${error.message}", error)
        }
        val text = (if (status in 200..299) connection.inputStream else connection.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (status !in 200..299) throw IllegalStateException(aiResponseError(text, "${request.providerName} model request failed with status $status."))
        parseAiModels(provider, Json.parseToJsonElement(text).jsonObject)
    } finally {
        connection.disconnect()
    }
}

/**
 * Says which step stalled, since the fix differs: [sentAfterMs] is when the request body finished sending (-1 if it never did),
 * [elapsedMs] how long the whole attempt ran.
 */
private fun timeoutMessage(providerName: String, sentAfterMs: Long, elapsedMs: Long): String =
    if (sentAfterMs < 0) "Could not send the request to $providerName (no connection after ${elapsedMs / 1000} seconds). Check the network, VPN or proxy."
    else "$providerName received the request (sent in ${sentAfterMs} ms) but sent no reply within ${(elapsedMs - sentAfterMs) / 1000} seconds."
