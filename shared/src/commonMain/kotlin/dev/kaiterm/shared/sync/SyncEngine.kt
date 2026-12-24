package dev.kaiterm.shared.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** The cloud and local histories can't be merged; the user must choose which wins. [reason] is `unrelated_history` or `remote_changed`. */
class SyncConflictException(override val message: String, val reason: String = "remote_changed") : IllegalStateException(message)

/**
 * Where a platform keeps the sign-in session and the per-device sync state (revisions, hashes, errors) as JSON values, and how it
 * protects the tokens and passphrase it stores.
 */
interface SyncSession {
    fun load(): JsonObject
    /** Sets each value; a null or JsonNull value removes the key. */
    fun update(values: Map<String, JsonElement?>)
    fun clear()
    /** Protects [value] for local storage; the engine stores what this returns under [field]. */
    fun protect(value: String, field: String): JsonElement
    fun unprotect(value: JsonElement?, field: String): String
    /** Runs [block] with a lock that keeps two windows or processes from refreshing the session at once. */
    suspend fun <T> withRefreshLock(failedAccessToken: String, block: suspend () -> T): T
}

/** How a platform stores secrets inside its own copy of the settings document. */
interface SyncDocumentCodec {
    /** [document] as it is stored on this device, with every secret as plain text (for hashing and encrypting). */
    fun logical(document: JsonObject): JsonObject
    /** A downloaded or restored document (plain-text secrets) in this device's storage form. */
    fun toLocal(document: JsonObject): JsonObject
}

/** Documents stored with plain-text secrets (the desktop app encrypts the whole file instead). */
object PlainDocumentCodec : SyncDocumentCodec {
    override fun logical(document: JsonObject) = document
    override fun toLocal(document: JsonObject) = document
}

/** What a sync pass did. */
sealed class SyncOutcome {
    /** Nothing to do: the cloud and this device agree, or sync isn't set up. */
    data class Current(val revision: Int?, val reason: String = "current") : SyncOutcome()
    data class Uploaded(val revision: Int?) : SyncOutcome()
    /** The cloud changed and this device had no unsent changes: [document] (device storage form) replaces the local one. */
    data class Downloaded(val document: JsonObject, val revision: Int?) : SyncOutcome()
}

/**
 * The cloud sync state machine, one implementation for Android and the desktop app: sign-in and session refresh, the
 * passphrase, download, upload, conflict detection, and the revision/hash bookkeeping. Each platform supplies a [SyncSession]
 * for storage, a [SyncDocumentCodec] for its document format, and does its own UI and file handling.
 */
class SyncEngine(
    private val session: SyncSession,
    private val codec: SyncDocumentCodec,
    private val transport: AccountTransport,
    private val cipher: SyncCipher,
    /** Milliseconds since the epoch. */
    private val nowMillis: () -> Long,
    private val deviceName: () -> String = { "KaiTerm" }
) {
    private val mutex = Mutex()
    private val passkeyCode = MutableStateFlow("")

    private suspend fun call(action: String, body: JsonObject = JsonObject(emptyMap()), token: String? = null): JsonObject = transport.request(action, body, token)

    val signedIn: Boolean get() = session.load().let { it["access_token"] != null && it["refresh_token"] != null }
    val hasPassphrase: Boolean get() = session.load()["encrypted_passphrase"] != null
    val canSync: Boolean get() = signedIn && hasPassphrase && session.load()["last_revision"] != null
    val revision: Int? get() = session.load()["last_revision"]?.jsonPrimitive?.intOrNull
    val updatedAt: String? get() = session.load()["updated_at"]?.jsonPrimitive?.contentOrNull
    val syncErrorMessage: String? get() = session.load()["last_auto_sync_error"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
    val user: JsonObject? get() = session.load()["user"] as? JsonObject
    val accountEmail: String? get() = user?.get("email")?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)

    // ---- account ----

    suspend fun startEmail(email: String) {
        call("email_start", buildJsonObject { put("email", email.trim()) })
    }

    suspend fun verifyEmail(email: String, code: String): JsonObject =
        call("email_verify", buildJsonObject {
            put("email", email.trim()); put("code", code.trim()); put("device_name", deviceName())
        }).also(::saveSession)

    suspend fun loginWithRecoveryCode(email: String, recoveryCode: String): JsonObject =
        call("recovery_login", buildJsonObject {
            put("email", email.trim()); put("recovery_code", recoveryCode.trim()); put("device_name", deviceName())
        }).also(::saveSession)

    suspend fun startPasskeyLogin(): JsonObject = call("passkey_login_start")

    suspend fun startPasskeyEnrollment(replace: Boolean): JsonObject =
        authenticatedRequest("passkey_enroll_start", buildJsonObject { put("replace", replace) })

    /**
     * The code the browser shows once a passkey sign-in is accepted there, as the user typed it into this app. The server only
     * signs in the app that repeats it, so a passkey link opened by someone else signs nobody in.
     */
    fun enterPasskeyCode(code: String) { passkeyCode.value = code.filter { it in '0'..'9' } }

    /**
     * Waits (up to five minutes) for the browser passkey step to finish; a login also saves the session, and only finishes once
     * the code shown in the browser was given to [enterPasskeyCode].
     */
    suspend fun pollPasskey(flowId: String, pollToken: String, saveLogin: Boolean): JsonObject {
        passkeyCode.value = ""
        val expiresAt = nowMillis() + 300_000
        while (nowMillis() < expiresAt) {
            delay(1_500)
            val code = passkeyCode.value
            val result = call("passkey_flow_poll", buildJsonObject {
                put("flow_id", flowId); put("poll_token", pollToken)
                if (saveLogin) put("device_name", deviceName())
                if (saveLogin && code.length == 6) put("confirmation_code", code)
            })
            if (result["pending"]?.jsonPrimitive?.booleanOrNull != true) {
                if (saveLogin && result["access_token"] != null) saveSession(result)
                if (!saveLogin) refreshInfo()
                return result
            }
        }
        error("The passkey request expired. Try again.")
    }

    suspend fun refreshInfo(): JsonObject = authenticatedRequest("sync_info").also { result ->
        (result["user"] as? JsonObject)?.let { session.update(mapOf("user" to it)) }
    }

    suspend fun saveSyncPassphrase(passphrase: String) {
        require(signedIn) { "Sign in to sync before saving the sync passphrase." }
        require(passphrase.length >= 8) { "Sync passphrase must be at least 8 characters." }
        recordUser(authenticatedRequest("sync_info"))
        session.update(mapOf(
            "encrypted_passphrase" to session.protect(passphrase, "sync passphrase"),
            "last_auto_sync_error" to null,
            "updated_at" to now()
        ))
    }

    suspend fun logout() {
        runCatching { authenticatedRequest("session_revoke") }
        session.clear()
    }

    /** Forgets the sign-in and sync history on this device (the settings document is untouched). */
    fun resetLocalCredentials() = session.update(AUTH_AND_SYNC_FIELDS.associateWith { null })

    // ---- documents ----

    /** The hash that tells whether a document changed since it was last synced: defaults filled in, local-only settings left out. */
    fun hashDocument(document: JsonObject): String = syncDocumentHash(codec.logical(document), cipher)

    private fun baselineHash(state: JsonObject): String? {
        val baseline = state["sync_baseline"] ?: return null
        val logical = Json.parseToJsonElement(session.unprotect(baseline, "sync baseline")).jsonObject
        return syncDocumentHash(logical, cipher)
    }

    private fun protectBaseline(document: JsonObject): JsonElement =
        session.protect(codec.logical(document).toString(), "sync baseline")

    /** Records that the document was saved, so a later sync knows whether it has changes to send. */
    fun markLocalChange(document: JsonObject) {
        if (!canSync) return
        val state = session.load()
        val hash = hashDocument(document)
        session.update(mapOf(
            "last_saved_hash" to JsonPrimitive(hash),
            "dirty_since_revision" to if (hash == baselineHash(state)) null
                else state["last_revision"] ?: JsonPrimitive(-1)
        ))
    }

    /**
     * Replaces local settings with the cloud copy; returns the document (this device's local-only settings kept). [persist]
     * stores it and runs before the new revision is recorded: if the document cannot be stored, the sync state stays where it
     * was, so the next sync fetches the cloud copy again instead of uploading the older local one over it.
     */
    suspend fun download(passphrase: String, localDocument: JsonObject?, persist: suspend (JsonObject) -> Unit = {}): JsonObject =
        mutex.withLock { downloadLocked(passphrase, localDocument, persist) }

    /** Sends [document] to the cloud; [force] replaces whatever is there, otherwise the cloud must still be at the revision this device last saw. */
    suspend fun upload(document: JsonObject, passphrase: String = "", force: Boolean = true): SyncOutcome = mutex.withLock { uploadLocked(document, passphrase, force) }

    /**
     * Brings this device and the cloud together: uploads local changes when the cloud hasn't moved, downloads when only the
     * cloud changed. Throws [SyncConflictException] when both changed. With [uploadLocal] false it only checks for and applies cloud changes.
     * A downloaded document is stored through [persist], as in [download].
     */
    suspend fun sync(document: JsonObject, uploadLocal: Boolean = true, persist: suspend (JsonObject) -> Unit = {}): SyncOutcome = try {
        mutex.withLock {
            if (!signedIn || !hasPassphrase) return@withLock SyncOutcome.Current(revision, "not_configured")
            val passphrase = resolvePassphrase("")
            val state = session.load()
            val info = authenticatedRequest("sync_info")
            recordUser(info)
            val remoteRevision = info["revision"]?.jsonPrimitive?.intOrNull
            val localRevision = state["last_revision"]?.jsonPrimitive?.intOrNull
            if (remoteRevision == null) return@withLock SyncOutcome.Current(null)
            val baselineHash = baselineHash(state)
            if (baselineHash == null) syncConflict("This device needs a cloud sync baseline. Choose Download Cloud or Upload Local.", "unrelated_history")
            if (remoteRevision == localRevision) {
                return@withLock if (uploadLocal) uploadLocked(document, passphrase, force = false) else SyncOutcome.Current(remoteRevision)
            }
            val related = localRevision != null && state["last_synced_revision"]?.jsonPrimitive?.intOrNull == localRevision
            if (!related) syncConflict("Local and cloud sync histories are unrelated. Choose Download Cloud or Upload Local.", "unrelated_history")
            val currentHash = hashDocument(document)
            if (currentHash != baselineHash) syncConflict("Cloud settings changed on another device before this device uploaded its local changes.", "remote_changed")
            SyncOutcome.Downloaded(downloadLocked(passphrase, document, persist), remoteRevision)
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: SyncConflictException) {
        throw error
    } catch (error: Exception) {
        session.update(mapOf("last_auto_sync_at" to now(), "last_auto_sync_error" to JsonPrimitive(error.message ?: "Cloud sync failed.")))
        throw error
    }

    private suspend fun downloadLocked(passphrase: String, localDocument: JsonObject?, persist: suspend (JsonObject) -> Unit): JsonObject {
        val activePassphrase = resolvePassphrase(passphrase)
        recordUser(authenticatedRequest("sync_info"))
        val result = authenticatedRequest("blob_get")
        val blob = result["blob"] as? JsonObject ?: error("No synced configuration exists on the server yet.")
        val remote = try {
            cipher.decrypt(blob, activePassphrase)
        } catch (error: Exception) {
            throw IllegalArgumentException("Could not decrypt cloud settings with that sync passphrase.", error)
        }
        require(remote["config"] is JsonObject && remote["connections"] is JsonArray) { "File must contain a KaiTerm settings object." }
        require(hasCriticalSyncData(remote)) { "Refusing to download cloud settings because they contain no secrets or commands." }
        val localized = preserveLocalOnlyConfig(codec.toLocal(stripLocalOnlyConfig(PortableSecrets.decrypt(remote, activePassphrase, cipher))), localDocument)
        val revision = result["revision"]?.jsonPrimitive?.intOrNull
        val hash = hashDocument(localized)
        persist(localized)
        session.update(mapOf(
            "encrypted_passphrase" to session.protect(activePassphrase, "sync passphrase"),
            "last_revision" to revision?.let(::JsonPrimitive),
            "last_synced_revision" to revision?.let(::JsonPrimitive),
            "last_synced_hash" to JsonPrimitive(hash),
            "sync_baseline" to protectBaseline(localized),
            "last_saved_hash" to JsonPrimitive(hash),
            "dirty_since_revision" to null,
            "last_auto_sync_error" to null,
            "updated_at" to (result["updated_at"] as? JsonPrimitive ?: now())
        ))
        return localized
    }

    private suspend fun uploadLocked(document: JsonObject, passphrase: String, force: Boolean): SyncOutcome {
        val activePassphrase = resolvePassphrase(passphrase)
        require(document["config"] is JsonObject && document["connections"] is JsonArray) { "File must contain a KaiTerm settings object." }
        val info = authenticatedRequest("sync_info")
        recordUser(info)
        val remoteRevision = info["revision"]?.jsonPrimitive?.intOrNull
        if (force && remoteRevision != null) require(hasCriticalSyncData(document)) {
            "Refusing to replace existing cloud settings because this computer has no secrets or commands. Download cloud settings instead."
        }
        val state = session.load()
        val expectedRevision = if (force) remoteRevision else state["last_revision"]?.jsonPrimitive?.intOrNull
        if (!force && remoteRevision != expectedRevision) syncConflict("Cloud settings changed. Download them before uploading again.", "remote_changed")
        val hash = hashDocument(document)
        if (!force && remoteRevision == expectedRevision && hash == baselineHash(state)) {
            recordSyncedState(activePassphrase, remoteRevision, hash, document, info)
            return SyncOutcome.Current(remoteRevision, "no_changes")
        }
        val salt = info["kdf_salt"]?.jsonPrimitive?.content ?: error("The account has no sync salt.")
        val portable = stripLocalOnlyConfig(PortableSecrets.encrypt(codec.logical(document), activePassphrase, cipher))
        val payload = buildJsonObject {
            put("blob", cipher.encrypt(portable, activePassphrase, salt))
            put("expected_revision", expectedRevision?.let(::JsonPrimitive) ?: JsonNull)
        }
        currentCoroutineContext().ensureActive()
        // Once an upload starts, keep its acknowledged revision even if a settings edit cancels this sync.
        val acknowledged = withContext(NonCancellable) {
            val result = try {
                authenticatedRequest("blob_put", payload)
            } catch (error: AccountException) {
                if (error.status == 409) syncConflict("Cloud settings changed since this device last pulled.", "remote_changed")
                throw error
            }
            val revision = result["revision"]?.jsonPrimitive?.intOrNull ?: error("Server returned no revision.")
            recordSyncedState(activePassphrase, revision, hash, document, result)
            revision
        }
        currentCoroutineContext().ensureActive()
        return SyncOutcome.Uploaded(acknowledged)
    }

    // ---- requests ----

    private suspend fun authenticatedRequest(action: String, body: JsonObject = JsonObject(emptyMap())): JsonObject {
        val token = session.unprotect(session.load()["access_token"], "sync sign-in").takeIf(String::isNotBlank) ?: error("Sign in to sync first.")
        return try {
            call(action, body, token)
        } catch (error: AccountException) {
            if (error.status != 401) throw error
            try {
                session.withRefreshLock(token) {
                    val current = session.unprotect(session.load()["access_token"], "sync sign-in")
                    if (current == token) {
                        val refresh = session.unprotect(session.load()["refresh_token"], "sync sign-in").takeIf(String::isNotBlank) ?: error("Sign in again.")
                        saveSession(call("session_refresh", buildJsonObject { put("refresh_token", refresh) }))
                    }
                }
            } catch (refreshError: AccountException) {
                // The server only 401s session_refresh for a permanently dead refresh token (expired, revoked or already used),
                // never transiently. Keeping it would fail the same way on every future attempt, so every authenticated call
                // clears it here: signed-in state goes false and the automatic sync triggers stop instead of a recurring error.
                if (refreshError.status == 401) {
                    resetLocalCredentials()
                    throw IllegalStateException("Your KaiTerm session expired. Sign in again in Account & Data.", refreshError)
                }
                throw refreshError
            }
            val refreshed = session.unprotect(session.load()["access_token"], "sync sign-in").takeIf(String::isNotBlank) ?: error("Sign in again.")
            call(action, body, refreshed)
        }
    }

    private fun saveSession(result: JsonObject) {
        val accessToken = result["access_token"]?.jsonPrimitive?.contentOrNull ?: error("The account server did not return a complete session.")
        val refreshToken = result["refresh_token"]?.jsonPrimitive?.contentOrNull ?: error("The account server did not return a complete session.")
        val previous = session.load()
        session.update(mapOf(
            "access_token" to session.protect(accessToken, "sync sign-in"),
            "refresh_token" to session.protect(refreshToken, "sync sign-in"),
            "access_expires_at" to result["access_expires_at"],
            "refresh_expires_at" to result["refresh_expires_at"],
            "user" to (result["user"] ?: previous["user"]),
            "updated_at" to now()
        ))
    }

    private fun resolvePassphrase(value: String): String {
        val passphrase = value.ifBlank { session.unprotect(session.load()["encrypted_passphrase"], "sync passphrase") }
        require(passphrase.length >= 8) { "Sync passphrase must be at least 8 characters." }
        return passphrase
    }

    private fun recordUser(result: JsonObject) {
        val user = result["user"] as? JsonObject
        if (user != null) session.update(mapOf("user" to user))
    }

    private fun recordSyncedState(passphrase: String, revision: Int?, hash: String, document: JsonObject, result: JsonObject) {
        val previous = session.load()
        session.update(mapOf(
            "encrypted_passphrase" to session.protect(passphrase, "sync passphrase"),
            "user" to (result["user"] ?: previous["user"]),
            "updated_at" to (result["updated_at"] as? JsonPrimitive ?: now()),
            "last_revision" to revision?.let(::JsonPrimitive),
            "last_synced_revision" to revision?.let(::JsonPrimitive),
            "last_synced_hash" to JsonPrimitive(hash),
            "sync_baseline" to protectBaseline(document),
            "last_saved_hash" to JsonPrimitive(hash),
            "dirty_since_revision" to null,
            "last_auto_sync_at" to now(),
            "last_auto_sync_error" to null
        ))
    }

    private fun syncConflict(message: String, reason: String): Nothing {
        session.update(mapOf("last_auto_sync_at" to now(), "last_auto_sync_error" to JsonPrimitive(message)))
        throw SyncConflictException(message, reason)
    }

    private fun now() = JsonPrimitive(isoInstant(nowMillis()))

    companion object {
        /** Everything the session and sync history store; cleared when the sign-in is forgotten. */
        val AUTH_AND_SYNC_FIELDS = listOf(
            "access_token", "refresh_token", "access_expires_at", "refresh_expires_at", "encrypted_passphrase",
            "last_revision", "last_synced_revision", "last_synced_hash", "last_saved_hash", "dirty_since_revision", "sync_baseline", "user",
            "last_auto_sync_error"
        )
    }
}

/** The hash of a document in its logical form (plain-text secrets): defaults filled in, this device's local-only settings left out. */
fun syncDocumentHash(logical: JsonObject, cipher: SyncCipher): String {
    val stable = stableJson(stripLocalOnlyConfig(DefaultSettings.withDefaults(logical)))
    return cipher.sha256(stable.encodeToByteArray()).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}

private fun stableJson(value: JsonElement): String = when (value) {
    is JsonObject -> value.entries.sortedBy(Map.Entry<String, JsonElement>::key)
        .joinToString(prefix = "{", postfix = "}") { (key, item) -> "${JsonPrimitive(key)}:${stableJson(item)}" }
    is JsonArray -> value.joinToString(prefix = "[", postfix = "]", transform = ::stableJson)
    else -> value.toString()
}

/** An epoch time in milliseconds as an ISO-8601 UTC instant, without a date library. */
fun isoInstant(epochMillis: Long): String {
    val days = epochMillis.floorDiv(86_400_000L)
    val millisOfDay = epochMillis - days * 86_400_000L
    val z = days + 719_468
    val era = (if (z >= 0) z else z - 146_096) / 146_097
    val dayOfEra = z - era * 146_097
    val yearOfEra = (dayOfEra - dayOfEra / 1_460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
    val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
    val monthIndex = (5 * dayOfYear + 2) / 153
    val day = dayOfYear - (153 * monthIndex + 2) / 5 + 1
    val month = if (monthIndex < 10) monthIndex + 3 else monthIndex - 9
    val year = yearOfEra + era * 400 + if (month <= 2) 1 else 0
    fun pad(value: Long, width: Int) = value.toString().padStart(width, '0')
    return "${pad(year, 4)}-${pad(month, 2)}-${pad(day, 2)}T${pad(millisOfDay / 3_600_000, 2)}:${pad(millisOfDay / 60_000 % 60, 2)}:" +
        "${pad(millisOfDay / 1_000 % 60, 2)}.${pad(millisOfDay % 1_000, 3)}Z"
}
