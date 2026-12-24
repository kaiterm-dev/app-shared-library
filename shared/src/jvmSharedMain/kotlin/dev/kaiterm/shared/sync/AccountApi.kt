package dev.kaiterm.shared.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URI

class AccountApi(private val serverUrl: String = "https://api.kaiterm.dev") : AccountTransport {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun request(action: String, body: JsonObject, token: String?): JsonObject =
        withContext(Dispatchers.IO) {
            val connection = URI.create(serverUrl).toURL().openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Accept", "application/json")
                token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
                val payload = buildJsonObject {
                    put("action", JsonPrimitive(action))
                    body.forEach { (key, value) -> put(key, value) }
                }
                connection.outputStream.use { it.write(payload.toString().toByteArray()) }
                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val parsed = runCatching { json.parseToJsonElement(response).let { it as JsonObject } }
                    .getOrElse { throw AccountException(status, "Account server returned invalid JSON.") }
                if (status !in 200..299 || parsed["ok"]?.jsonPrimitive?.booleanOrNull == false) {
                    throw AccountException(status, parsed["error"]?.jsonPrimitive?.content ?: "Account request failed.")
                }
                parsed
            } finally {
                connection.disconnect()
            }
        }
}
