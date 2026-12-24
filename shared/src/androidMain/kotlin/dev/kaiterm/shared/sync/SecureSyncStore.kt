package dev.kaiterm.shared.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.*
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecureSyncStore(context: Context) {
    private val preferences = context.getSharedPreferences("kaiterm_sync", Context.MODE_PRIVATE)
    private val documentFile = File(context.filesDir, "synced-settings.json")

    init {
        if (!documentFile.exists()) saveDocument(DefaultSettings.document)
    }

    var accessToken: String?
        get() = decrypt(preferences.getString("access_token", null))
        set(value) = putSecret("access_token", value)
    var refreshToken: String?
        get() = decrypt(preferences.getString("refresh_token", null))
        set(value) = putSecret("refresh_token", value)
    var passphrase: String?
        get() = decrypt(preferences.getString("sync_passphrase", null))
        set(value) = putSecret("sync_passphrase", value)
    var syncBaseline: String?
        get() = decrypt(preferences.getString("sync_baseline", null))
        set(value) = putSecret("sync_baseline", value)
    var userJson: String?
        get() = preferences.getString("user", null)
        set(value) = preferences.edit().putString("user", value).apply()
    var revision: Int?
        get() = if (preferences.contains("revision")) preferences.getInt("revision", 0) else null
        set(value) {
            val edit = preferences.edit()
            if (value == null) edit.remove("revision") else edit.putInt("revision", value)
            edit.apply()
        }
    var lastSyncedRevision: Int?
        get() = if (preferences.contains("last_synced_revision")) preferences.getInt("last_synced_revision", 0) else null
        set(value) {
            val edit = preferences.edit()
            if (value == null) edit.remove("last_synced_revision") else edit.putInt("last_synced_revision", value)
            edit.apply()
        }
    var lastSyncedHash: String?
        get() = preferences.getString("last_synced_hash", null)
        set(value) {
            val edit = preferences.edit()
            if (value.isNullOrBlank()) edit.remove("last_synced_hash") else edit.putString("last_synced_hash", value)
            edit.apply()
        }
    var lastSavedHash: String?
        get() = preferences.getString("last_saved_hash", null)
        set(value) {
            val edit = preferences.edit()
            if (value.isNullOrBlank()) edit.remove("last_saved_hash") else edit.putString("last_saved_hash", value)
            edit.apply()
        }
    var dirtySinceRevision: Int?
        get() = if (preferences.contains("dirty_since_revision")) preferences.getInt("dirty_since_revision", 0) else null
        set(value) {
            val edit = preferences.edit()
            if (value == null) edit.remove("dirty_since_revision") else edit.putInt("dirty_since_revision", value)
            edit.apply()
        }
    var updatedAt: String?
        get() = preferences.getString("updated_at", null)
        set(value) = preferences.edit().putString("updated_at", value).apply()
    var lastSyncError: String?
        get() = preferences.getString("last_auto_sync_error", null)
        set(value) {
            val edit = preferences.edit()
            if (value.isNullOrBlank()) edit.remove("last_auto_sync_error") else edit.putString("last_auto_sync_error", value)
            edit.apply()
        }
    var recentConnectionUuids: List<String>
        get() = preferences.getString("recent_connection_uuids", "")
            ?.split(',')
            ?.map(String::trim)
            ?.filter(String::isNotBlank)
            .orEmpty()
        set(value) = preferences.edit()
            .putString("recent_connection_uuids", value.distinct().take(5).joinToString(","))
            .apply()

    fun acknowledgedOptionsWarning(connectionUuid: String): String? =
        preferences.getString("ack_ssh_options_warning_$connectionUuid", null)

    fun acknowledgeOptionsWarning(connectionUuid: String, checksum: String) {
        preferences.edit().putString("ack_ssh_options_warning_$connectionUuid", checksum).apply()
    }

    fun rememberedStartupActions(connectionUuid: String): String? =
        preferences.getString("mobile_startup_actions_$connectionUuid", null)

    fun rememberStartupActions(connectionUuid: String, checksum: String) {
        preferences.edit().putString("mobile_startup_actions_$connectionUuid", checksum).apply()
    }

    fun saveSession(result: JsonObject) {
        accessToken = result["access_token"]?.jsonPrimitive?.content
        refreshToken = result["refresh_token"]?.jsonPrimitive?.content
        result["user"]?.let { userJson = it.toString() }
    }

    fun saveDocument(document: JsonObject) {
        val temporary = File(documentFile.parentFile, "${documentFile.name}.tmp")
        temporary.writeText(document.toString())
        if (!temporary.renameTo(documentFile)) {
            temporary.copyTo(documentFile, overwrite = true)
            temporary.delete()
        }
        markLocalChange(document)
        WorkspaceChanges.documentSaved()
    }

    /** Notes whether the saved document differs from the last synced one, so the next sync knows it has changes to send. */
    private fun markLocalChange(document: JsonObject) {
        if (accessToken.isNullOrEmpty() || refreshToken.isNullOrEmpty() || passphrase.isNullOrEmpty() || revision == null) return
        val hash = runCatching { syncDocumentHash(AndroidDocumentCodec(this).logical(document), SyncCrypto.cipher) }.getOrNull() ?: return
        lastSavedHash = hash
        val baselineHash = syncBaseline?.let { runCatching { syncDocumentHash(Json.parseToJsonElement(it).jsonObject, SyncCrypto.cipher) }.getOrNull() }
        dirtySinceRevision = if (hash == baselineHash) null else revision ?: -1
    }

    fun loadDocument(): JsonObject? = runCatching {
        Json.parseToJsonElement(documentFile.readText()) as JsonObject
    }.getOrNull()

    fun clearSession() {
        preferences.edit()
            .remove("access_token").remove("refresh_token").remove("sync_passphrase").remove("sync_baseline")
            .remove("user").remove("revision").remove("updated_at")
            .remove("last_synced_revision").remove("last_synced_hash")
            .remove("last_saved_hash").remove("dirty_since_revision").remove("last_auto_sync_error")
            .apply()
    }

    fun encryptLocalSecret(value: String): JsonObject {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        return buildJsonObject {
            put("__kaiterm_local_secret", true)
            put("version", 1)
            put("backend", "android-keystore")
            put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            put("data", Base64.encodeToString(cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP))
        }
    }

    fun decryptLocalSecret(secret: JsonObject): String {
        require(secret["__kaiterm_local_secret"]?.jsonPrimitive?.booleanOrNull == true && secret["version"]?.jsonPrimitive?.intOrNull == 1) {
            "Unsupported local secret format."
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            secretKey(),
            GCMParameterSpec(128, Base64.decode(secret.getValue("iv").jsonPrimitive.content, Base64.DEFAULT))
        )
        return cipher.doFinal(Base64.decode(secret.getValue("data").jsonPrimitive.content, Base64.DEFAULT)).toString(Charsets.UTF_8)
    }

    private fun putSecret(key: String, value: String?) {
        val edit = preferences.edit()
        if (value.isNullOrEmpty()) edit.remove(key) else edit.putString(key, encrypt(value))
        edit.apply()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(value: String?): String? = value?.let {
        runCatching {
            val bytes = Base64.decode(it, Base64.DEFAULT)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            cipher.doFinal(bytes.copyOfRange(12, bytes.size)).toString(Charsets.UTF_8)
        }.getOrNull()
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keyStore.getKey(KEY_ALIAS, null) as? SecretKey ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(
                    KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
            }.generateKey()
    }

    private companion object {
        const val KEY_ALIAS = "kaiterm.sync.credentials.v1"
    }
}
