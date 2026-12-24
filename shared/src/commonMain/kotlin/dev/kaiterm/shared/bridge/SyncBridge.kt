@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.kaiterm.shared.bridge

import dev.kaiterm.shared.sync.AccountException
import dev.kaiterm.shared.sync.AccountTransport
import dev.kaiterm.shared.sync.BackupCodec
import dev.kaiterm.shared.sync.ConnectionCsvExporter
import dev.kaiterm.shared.sync.ConnectionCsvImporter
import dev.kaiterm.shared.sync.CryptoPlatform
import dev.kaiterm.shared.sync.PortableSecrets
import dev.kaiterm.shared.sync.SyncCipher
import dev.kaiterm.shared.sync.SyncConflictException
import dev.kaiterm.shared.sync.SyncDocumentCodec
import dev.kaiterm.shared.sync.SyncEngine
import dev.kaiterm.shared.sync.SyncOutcome
import dev.kaiterm.shared.sync.SyncSession
import dev.kaiterm.shared.sync.mergeCsvImport
import dev.kaiterm.shared.sync.preserveLocalOnlyConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.uuid.Uuid

/** Where the iOS app keeps the sign-in session and sync state; JSON object text in and out, tokens protected by the platform. */
interface SyncStorage {
    /** The session and sync state as a JSON object; tokens and the passphrase come back as the strings [protect] returned. */
    fun load(): String
    /** Sets each key of the JSON object; a null value removes the key. */
    fun update(valuesJson: String)
    fun clear()
    /** What to store for a token or the passphrase (the Keychain holds the real value). */
    fun protect(value: String, field: String): String
    fun unprotect(stored: String?, field: String): String
}

/** This device's local secret encryption (the iOS Keychain key), on text. */
interface LocalSecrets {
    /** The encrypted form of [value] as JSON object text. */
    @Throws(Exception::class)
    fun encrypt(value: String): String
    @Throws(Exception::class)
    fun decrypt(secretJson: String): String
}

/** Account server requests as text. */
interface AccountTextTransport {
    /** Returns `{"status": <HTTP status>, "body": <response JSON>}`; only network failures throw. */
    @Throws(Exception::class)
    suspend fun request(action: String, body: String, token: String?): String
}

private class StorageSession(private val storage: SyncStorage) : SyncSession {
    private val refreshLock = Mutex()
    override fun load(): JsonObject = Json.parseToJsonElement(storage.load()).jsonObject
    override fun update(values: Map<String, JsonElement?>) = storage.update(JsonObject(values.mapValues { it.value ?: JsonNull }).toString())
    override fun clear() = storage.clear()
    override fun protect(value: String, field: String): JsonElement = JsonPrimitive(storage.protect(value, field))
    override fun unprotect(value: JsonElement?, field: String): String =
        storage.unprotect((value as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content, field)
    override suspend fun <T> withRefreshLock(failedAccessToken: String, block: suspend () -> T): T = refreshLock.withLock { block() }
}

private class TransportAdapter(private val text: AccountTextTransport) : AccountTransport {
    override suspend fun request(action: String, body: JsonObject, token: String?): JsonObject {
        val envelope = Json.parseToJsonElement(text.request(action, body.toString(), token)).jsonObject
        val status = envelope["status"]?.jsonPrimitive?.intOrNull ?: 0
        val response = envelope["body"] as? JsonObject ?: throw AccountException(status, "Account server returned invalid JSON.")
        if (status !in 200..299 || response["ok"]?.jsonPrimitive?.booleanOrNull == false) {
            throw AccountException(status, response["error"]?.jsonPrimitive?.contentOrNull ?: "Account request failed.")
        }
        return response
    }
}

/** Secrets sit in the document encrypted by the device key; sync and backups see them as plain text. */
private class LocalSecretCodec(private val secrets: LocalSecrets, private val cipher: SyncCipher, private val passphrase: () -> String?) : SyncDocumentCodec {
    override fun logical(document: JsonObject): JsonObject = PortableSecrets.transform(document) { value ->
        when {
            value is JsonObject && value["__kaiterm_local_secret"]?.jsonPrimitive?.booleanOrNull == true -> JsonPrimitive(secrets.decrypt(value.toString()))
            value is JsonObject && value["__kaiterm_secret"]?.jsonPrimitive?.booleanOrNull == true ->
                JsonPrimitive(passphrase()?.let { cipher.decryptSecret(value, it) } ?: error("This encrypted secret requires the sync passphrase used when it was saved."))
            else -> value
        }
    }

    override fun toLocal(document: JsonObject): JsonObject = PortableSecrets.transform(document) { value ->
        val isLocal = value is JsonObject && value["__kaiterm_local_secret"]?.jsonPrimitive?.booleanOrNull == true
        val text = (value as? JsonPrimitive)?.contentOrNull.orEmpty()
        if (isLocal || value !is JsonPrimitive || text.isEmpty()) value else Json.parseToJsonElement(secrets.encrypt(text)).jsonObject
    }
}

/**
 * iOS's face of cloud sync, backups and CSV: the shared [SyncEngine] and codecs with every document passed as JSON text.
 * Results are JSON text too: a sync outcome is `{"kind": "uploaded" | "current" | "downloaded" | "conflict", ...}`.
 */
class SyncBridge(
    private val storage: SyncStorage,
    secrets: LocalSecrets,
    crypto: CryptoPlatform,
    transport: AccountTextTransport,
    deviceName: String,
    nowMillis: () -> Long
) {
    private val cipher = SyncCipher(crypto)
    private val session = StorageSession(storage)
    private val codec = LocalSecretCodec(secrets, cipher) { session.load()["encrypted_passphrase"]?.let { session.unprotect(it, "sync passphrase") }?.takeIf(String::isNotEmpty) }
    private val engine = SyncEngine(session, codec, TransportAdapter(transport), cipher, nowMillis) { deviceName }
    private val backups = BackupCodec(cipher)

    val signedIn: Boolean get() = engine.signedIn
    val hasPassphrase: Boolean get() = engine.hasPassphrase

    @Throws(Exception::class) suspend fun startEmail(email: String) = engine.startEmail(email)
    @Throws(Exception::class) suspend fun verifyEmail(email: String, code: String): String = engine.verifyEmail(email, code).toString()
    @Throws(Exception::class) suspend fun loginWithRecoveryCode(email: String, recoveryCode: String): String = engine.loginWithRecoveryCode(email, recoveryCode).toString()
    @Throws(Exception::class) suspend fun startPasskeyLogin(): String = engine.startPasskeyLogin().toString()
    @Throws(Exception::class) suspend fun startPasskeyEnrollment(replace: Boolean): String = engine.startPasskeyEnrollment(replace).toString()
    @Throws(Exception::class) suspend fun pollPasskey(flowId: String, pollToken: String, enrollment: Boolean): String = engine.pollPasskey(flowId, pollToken, saveLogin = !enrollment).toString()
    fun enterPasskeyCode(code: String) = engine.enterPasskeyCode(code)
    @Throws(Exception::class) suspend fun refreshInfo(): String = engine.refreshInfo().toString()
    @Throws(Exception::class) suspend fun savePassphrase(passphrase: String) = engine.saveSyncPassphrase(passphrase)
    @Throws(Exception::class) suspend fun logout() = engine.logout()

    /**
     * The cloud document in this device's storage form. [save] stores it and answers whether that worked; the sync state only
     * moves to the new revision once it has (see [SyncEngine.download]).
     */
    @Throws(Exception::class)
    suspend fun download(passphrase: String, localDocumentJson: String?, save: (String) -> Boolean): String =
        engine.download(passphrase, localDocumentJson?.let(::parse), persist(save)).toString()

    @Throws(Exception::class)
    suspend fun upload(documentJson: String, passphrase: String, force: Boolean): String = outcome { engine.upload(parse(documentJson), passphrase, force) }

    @Throws(Exception::class)
    suspend fun sync(documentJson: String, uploadLocal: Boolean, save: (String) -> Boolean): String = outcome { engine.sync(parse(documentJson), uploadLocal, persist(save)) }

    private fun persist(save: (String) -> Boolean): suspend (JsonObject) -> Unit =
        { check(save(it.toString())) { "The downloaded settings could not be stored on this device." } }

    @Throws(Exception::class)
    fun markLocalChange(documentJson: String) = engine.markLocalChange(parse(documentJson))

    @Throws(Exception::class)
    fun exportBackup(documentJson: String, password: String): String = backups.encode(codec.logical(parse(documentJson)), password)

    /** The restored settings in this device's storage form, with this device's local-only settings kept. */
    @Throws(Exception::class)
    fun restoreBackup(text: String, password: String, localDocumentJson: String?): String {
        val restored = preserveLocalOnlyConfig(codec.toLocal(backups.decode(text, password)), localDocumentJson?.let(::parse))
        return restored.toString()
    }

    @Throws(Exception::class)
    fun exportConnectionsCsv(documentJson: String): String = ConnectionCsvExporter.export(codec.logical(parse(documentJson)))

    /** `{"document": <merged document>, "imported": n, "secrets": n, "skippedRows": n, "skippedReasons": [...]}`. */
    @Throws(Exception::class)
    fun importConnectionsCsv(documentJson: String, csv: String): String {
        val imported = ConnectionCsvImporter.parse(csv) { Uuid.random().toString() }
        val merged = mergeCsvImport(parse(documentJson), imported) { secrets ->
            codec.toLocal(buildJsonObject {
                put("config", buildJsonObject { put("encrypted_entities", JsonArray(secrets)) })
                put("connections", buildJsonArray {})
            })["config"]!!.jsonObject["encrypted_entities"]!!.jsonArray.map { it.jsonObject }
        }
        return buildJsonObject {
            put("document", merged)
            put("imported", imported.connections.size)
            put("secrets", imported.secrets.size)
            put("skippedRows", imported.skippedRows)
            put("skippedReasons", JsonArray(imported.skippedReasons.map(::JsonPrimitive)))
        }.toString()
    }

    private suspend fun outcome(block: suspend () -> SyncOutcome): String = try {
        when (val result = block()) {
            is SyncOutcome.Uploaded -> buildJsonObject { put("kind", "uploaded"); put("revision", result.revision) }
            is SyncOutcome.Current -> buildJsonObject { put("kind", "current"); put("revision", result.revision); put("reason", result.reason) }
            is SyncOutcome.Downloaded -> buildJsonObject { put("kind", "downloaded"); put("revision", result.revision); put("document", result.document) }
        }.toString()
    } catch (error: SyncConflictException) {
        buildJsonObject { put("kind", "conflict"); put("reason", error.reason); put("message", error.message) }.toString()
    }

    private fun parse(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
}
