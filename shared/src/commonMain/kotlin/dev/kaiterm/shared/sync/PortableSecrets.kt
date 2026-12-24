package dev.kaiterm.shared.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The secrets in a settings document (connection passwords and keys, secret rows, AI keys), moved between plain text and the
 * portable encrypted form used by cloud sync and backups. Every platform reads and writes the same format.
 */
object PortableSecrets {
    private val entityFields = setOf("password", "key_passphrase", "private_key")
    private val connectionFields = setOf("auth_password", "auth_key_passphrase", "auth_private_key")
    private val aiFields = setOf("api_key")

    /** [document] with [transform] applied to every secret value. */
    fun transform(document: JsonObject, transform: (JsonElement) -> JsonElement): JsonObject {
        fun rows(value: JsonElement?, fields: Set<String>) = JsonArray((value as? JsonArray).orEmpty().map { element ->
            val row = element as? JsonObject ?: return@map element
            JsonObject(row.mapValues { (key, item) -> if (key in fields && item !is JsonNull) transform(item) else item })
        })
        val config = document.getValue("config").jsonObject
        val nextConfig = JsonObject(config + mapOf(
            "encrypted_entities" to rows(config["encrypted_entities"], entityFields),
            "ai_configurations" to rows(config["ai_configurations"], aiFields)
        ))
        return JsonObject(document + mapOf("config" to nextConfig, "connections" to rows(document["connections"], connectionFields)))
    }

    /** Plain-text secrets to the portable form, protected by [passphrase]. */
    fun encrypt(document: JsonObject, passphrase: String, cipher: SyncCipher): JsonObject = transform(document) { value ->
        if (value is JsonNull || value is JsonPrimitive && value.content.isEmpty() || isPortable(value)) value
        else cipher.encryptSecret(value.jsonPrimitive.content, passphrase)
    }

    /** The portable form back to plain text; an unencrypted secret in a portable document is refused. */
    fun decrypt(document: JsonObject, passphrase: String, cipher: SyncCipher): JsonObject = transform(document) { value ->
        when {
            value is JsonNull || value is JsonPrimitive && value.content.isEmpty() -> value
            isPortable(value) -> JsonPrimitive(cipher.decryptSecret(value.jsonObject, passphrase))
            else -> throw IllegalArgumentException("Portable settings contain an unencrypted secret.")
        }
    }

    private fun isPortable(value: JsonElement) = value is JsonObject && value["__kaiterm_secret"]?.jsonPrimitive?.booleanOrNull == true
}
