package dev.kaiterm.shared.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The KaiTerm backup file: settings JSON whose secrets are encrypted with the backup password. Read and written the same way everywhere. */
class BackupCodec(private val cipher: SyncCipher) {
    private val json = Json { prettyPrint = true }

    /** [document] (plain-text secrets) as backup file text; this device's local-only settings are left out. */
    fun encode(document: JsonObject, password: String): String {
        require(password.length >= 8) { "Backup passwords must be at least 8 characters." }
        validate(document)
        return json.encodeToString(JsonObject.serializer(), stripLocalOnlyConfig(PortableSecrets.encrypt(document, password, cipher))) + "\n"
    }

    /** Backup file text back to a settings document with plain-text secrets (v2 whole-file encryption is also read). */
    fun decode(text: String, password: String): JsonObject {
        require(password.length >= 8) { "Enter the backup password before restoring this backup." }
        val parsed = runCatching { Json.parseToJsonElement(text).jsonObject }
            .getOrElse { throw IllegalArgumentException("Could not read this KaiTerm backup as JSON.", it) }
        val document = if (isEncrypted(parsed)) decryptFile(parsed, password) else parsed
        validate(document)
        return PortableSecrets.decrypt(document, password, cipher)
    }

    private fun decryptFile(backup: JsonObject, password: String): JsonObject = try {
        val kdf = backup.getValue("kdf").jsonObject
        val key = cipher.backupKey(password, SyncCipher.decode(kdf.getValue("salt").jsonPrimitive.content))
        val plaintext = cipher.decryptBackupFile(
            key, SyncCipher.decode(backup.getValue("iv").jsonPrimitive.content),
            SyncCipher.decode(backup.getValue("data").jsonPrimitive.content) + SyncCipher.decode(backup.getValue("tag").jsonPrimitive.content)
        )
        Json.parseToJsonElement(plaintext.decodeToString()).jsonObject
    } catch (error: Exception) {
        throw IllegalArgumentException("Could not decrypt this backup with that password.", error)
    }

    private fun isEncrypted(value: JsonObject): Boolean =
        value["format"]?.jsonPrimitive?.contentOrNull == "kaiterm-backup" &&
            value["version"]?.jsonPrimitive?.intOrNull == 2 && value["encrypted"]?.jsonPrimitive?.booleanOrNull == true

    private fun validate(document: JsonObject) {
        require(document["config"] is JsonObject && document["connections"] is JsonArray) { "File must contain a KaiTerm settings object." }
    }
}
