package dev.kaiterm.shared.sync

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The Android keystore-backed store as the sync engine's session: tokens and passphrase are encrypted by the store itself. */
internal class AndroidSyncSession(private val store: SecureSyncStore) : SyncSession {
    override fun load(): JsonObject {
        val values = mutableMapOf<String, JsonElement>()
        store.accessToken?.takeIf(String::isNotEmpty)?.let { values["access_token"] = JsonPrimitive(it) }
        store.refreshToken?.takeIf(String::isNotEmpty)?.let { values["refresh_token"] = JsonPrimitive(it) }
        store.passphrase?.takeIf(String::isNotEmpty)?.let { values["encrypted_passphrase"] = JsonPrimitive(it) }
        store.syncBaseline?.let { values["sync_baseline"] = JsonPrimitive(it) }
        store.userJson?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }?.let { values["user"] = it }
        store.revision?.let { values["last_revision"] = JsonPrimitive(it) }
        store.lastSyncedRevision?.let { values["last_synced_revision"] = JsonPrimitive(it) }
        store.lastSyncedHash?.takeIf(String::isNotBlank)?.let { values["last_synced_hash"] = JsonPrimitive(it) }
        store.lastSavedHash?.takeIf(String::isNotBlank)?.let { values["last_saved_hash"] = JsonPrimitive(it) }
        store.dirtySinceRevision?.let { values["dirty_since_revision"] = JsonPrimitive(it) }
        store.updatedAt?.let { values["updated_at"] = JsonPrimitive(it) }
        store.lastSyncError?.takeIf(String::isNotBlank)?.let { values["last_auto_sync_error"] = JsonPrimitive(it) }
        return JsonObject(values)
    }

    override fun update(values: Map<String, JsonElement?>) {
        values.forEach { (key, value) ->
            val text = (value as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull
            val number = text?.toIntOrNull()
            when (key) {
                "access_token" -> store.accessToken = text
                "refresh_token" -> store.refreshToken = text
                "encrypted_passphrase" -> store.passphrase = text
                "sync_baseline" -> store.syncBaseline = text
                "user" -> store.userJson = (value as? JsonObject)?.toString()
                "last_revision" -> store.revision = number
                "last_synced_revision" -> store.lastSyncedRevision = number
                "last_synced_hash" -> store.lastSyncedHash = text
                "last_saved_hash" -> store.lastSavedHash = text
                "dirty_since_revision" -> store.dirtySinceRevision = number
                "updated_at" -> store.updatedAt = text
                "last_auto_sync_error" -> store.lastSyncError = text
            }
        }
    }

    override fun clear() = store.clearSession()
    override fun protect(value: String, field: String): JsonElement = JsonPrimitive(value)
    override fun unprotect(value: JsonElement?, field: String): String = (value as? JsonPrimitive)?.contentOrNull.orEmpty()

    override suspend fun <T> withRefreshLock(failedAccessToken: String, block: suspend () -> T): T = refreshMutex.withLock { block() }

    private companion object {
        val refreshMutex = Mutex()
    }
}

/** Android keeps secrets in the settings document encrypted by the keystore; sync and backups see them as plain text. */
internal class AndroidDocumentCodec(private val store: SecureSyncStore) : SyncDocumentCodec {
    override fun logical(document: JsonObject): JsonObject = PortableSecrets.transform(document) { value ->
        when {
            value is JsonObject && value["__kaiterm_local_secret"]?.jsonPrimitive?.booleanOrNull == true -> JsonPrimitive(store.decryptLocalSecret(value))
            value is JsonObject && value["__kaiterm_secret"]?.jsonPrimitive?.booleanOrNull == true ->
                JsonPrimitive(store.passphrase?.let { SyncCrypto.decryptSecret(value, it.toCharArray()) }
                    ?: error("This encrypted secret requires the sync passphrase used when it was saved."))
            else -> value
        }
    }

    override fun toLocal(document: JsonObject): JsonObject = PortableSecrets.transform(document) { value ->
        val isLocal = value is JsonObject && value["__kaiterm_local_secret"]?.jsonPrimitive?.booleanOrNull == true
        val text = (value as? JsonPrimitive)?.contentOrNull.orEmpty()
        if (isLocal || value !is JsonPrimitive || text.isEmpty()) value else store.encryptLocalSecret(text)
    }
}
