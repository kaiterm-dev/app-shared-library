package dev.kaiterm.shared.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** A document with no secrets and no actions is almost certainly a fresh install; it must never replace real data. */
fun hasCriticalSyncData(document: JsonObject): Boolean {
    val config = document["config"] as? JsonObject ?: return false
    return (config["encrypted_entities"] as? JsonArray).orEmpty().isNotEmpty() ||
        (config["ssh_actions"] as? JsonArray).orEmpty().isNotEmpty()
}

/** Settings and interaction state that belong to one device and are never uploaded or exported. */
fun stripLocalOnlyConfig(document: JsonObject): JsonObject {
    val withoutLocalConfig = stripDeviceLocalConfig(document)
    val connections = (withoutLocalConfig["connections"] as? JsonArray)?.map { entry ->
        (entry as? JsonObject)?.let { JsonObject(it.filterKeys { key -> key !in localConnectionStateFields }) } ?: entry
    }
    return JsonObject(withoutLocalConfig + buildMap {
        connections?.let { put("connections", JsonArray(it)) }
    })
}

/** Hash format used before connection UI state became device-local. Kept only to clear old cache-only dirty markers. */
fun legacySyncDocumentHash(logical: JsonObject, cipher: SyncCipher): String {
    val stable = stableJsonForSync(DefaultSettings.withDefaults(stripDeviceLocalConfig(logical)))
    return cipher.sha256(stable.encodeToByteArray()).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}

private fun stripDeviceLocalConfig(document: JsonObject): JsonObject {
    val config = (document["config"] as? JsonObject)?.filterKeys { it !in SettingsSchema.localOnlyConfigFields }
    return JsonObject(document + buildMap {
        config?.let { put("config", JsonObject(it)) }
    })
}

/** Per-device connection UI choices. These must not make cloud settings appear locally edited. */
val localConnectionStateFields = setOf(
    "ack_ssh_options_warning_checksum",
    "mobile_startup_actions_checksum"
)

private fun stableJsonForSync(value: kotlinx.serialization.json.JsonElement): String = when (value) {
    is JsonObject -> value.entries.sortedBy(Map.Entry<String, kotlinx.serialization.json.JsonElement>::key)
        .joinToString(prefix = "{", postfix = "}") { (key, item) -> "${kotlinx.serialization.json.JsonPrimitive(key)}:${stableJsonForSync(item)}" }
    is JsonArray -> value.joinToString(prefix = "[", postfix = "]") { stableJsonForSync(it) }
    else -> value.toString()
}

/** [document] (downloaded or restored) with this device's own local-only settings put back. */
fun preserveLocalOnlyConfig(document: JsonObject, local: JsonObject?): JsonObject {
    val config = document["config"] as? JsonObject ?: return document
    val localValues = (local?.get("config") as? JsonObject)?.filterKeys { it in SettingsSchema.localOnlyConfigFields }.orEmpty()
    return JsonObject(document + ("config" to JsonObject(config + localValues)))
}


/**
 * [document] with a parsed connections CSV added. [localizeSecrets] puts the imported secret rows in this device's storage form;
 * Imported secrets are stored in this device's local form.
 */
fun mergeCsvImport(
    document: JsonObject,
    imported: CsvImportResult,
    localizeSecrets: (List<JsonObject>) -> List<JsonObject> = { it }
): JsonObject {
    val config = document["config"] as? JsonObject ?: JsonObject(emptyMap())
    val secrets = (config["encrypted_entities"] as? JsonArray).orEmpty() + localizeSecrets(imported.secrets)
    val connections = (document["connections"] as? JsonArray).orEmpty() + imported.connections
    val merged = JsonObject(document + mapOf(
        "config" to JsonObject(config + ("encrypted_entities" to JsonArray(secrets))),
        "connections" to JsonArray(connections)
    ))
    return merged
}
