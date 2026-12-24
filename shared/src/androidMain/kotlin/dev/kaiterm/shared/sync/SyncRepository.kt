package dev.kaiterm.shared.sync

import android.content.Context
import android.os.Build
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Android's face of cloud sync: the shared [SyncEngine] over the keystore-backed store, plus the local document, backups and
 * CSV files. All the sync rules (conflicts, revisions, refresh, limits) live in the engine the desktop app also runs.
 */
class SyncRepository(context: Context) {
    private val store = SecureSyncStore(context)
    private val codec = AndroidDocumentCodec(store)
    private val engine = SyncEngine(AndroidSyncSession(store), codec, AccountApi(), SyncCrypto.cipher, System::currentTimeMillis) { "KaiTerm Android ${Build.MODEL}" }

    val signedIn get() = engine.signedIn
    val hasPassphrase get() = engine.hasPassphrase
    val retainedDocument get() = store.loadDocument()
    val revision get() = store.revision
    val updatedAt get() = store.updatedAt
    val user get() = store.userJson

    suspend fun savePassphrase(value: String) = engine.saveSyncPassphrase(value)

    suspend fun startEmail(email: String) { engine.startEmail(email) }
    suspend fun verifyEmail(email: String, code: String): JsonObject = engine.verifyEmail(email, code)
    suspend fun loginWithRecoveryCode(email: String, recoveryCode: String): JsonObject = engine.loginWithRecoveryCode(email, recoveryCode)
    suspend fun startPasskeyLogin(): JsonObject = engine.startPasskeyLogin()
    suspend fun startPasskeyEnrollment(replace: Boolean): JsonObject = engine.startPasskeyEnrollment(replace)
    suspend fun pollPasskey(flowId: String, pollToken: String, enrollment: Boolean): JsonObject = engine.pollPasskey(flowId, pollToken, saveLogin = !enrollment)
    fun enterPasskeyCode(code: String) = engine.enterPasskeyCode(code)
    suspend fun refreshInfo(): JsonObject = engine.refreshInfo()
    suspend fun logout() = engine.logout()

    /** Replaces the local settings with the cloud copy. */
    suspend fun download(passphrase: String, @Suppress("UNUSED_PARAMETER") preserveDirtyConfig: Boolean = false): SyncDownload {
        return syncOperationMutex.withLock {
            val document = engine.download(passphrase, store.loadDocument()) { store.saveDocument(it) }
            SyncDownload(document, store.revision, store.updatedAt)
        }
    }

    /** Uploads the local settings; [force] replaces whatever the cloud has. */
    suspend fun uploadRetained(passphrase: String = "", force: Boolean = false): SyncUpload {
        return syncOperationMutex.withLock {
            val document = store.loadDocument()
                ?: error("Download cloud settings on this device before uploading. This protects unknown settings.")
            upload { engine.upload(document, passphrase, force) }
        }
    }

    suspend fun syncAfterLocalSave(): SyncUpload {
        return syncOperationMutex.withLock {
            val document = store.loadDocument() ?: return@withLock SyncUpload(skipped = true, reason = "not_configured")
            upload { engine.sync(document) { store.saveDocument(it) } }
        }
    }

    suspend fun checkRemoteUpdates(): SyncUpload {
        return syncOperationMutex.withLock {
            val document = store.loadDocument() ?: return@withLock SyncUpload(skipped = true, reason = "not_configured")
            upload { engine.sync(document, uploadLocal = false) { store.saveDocument(it) } }
        }
    }

    private suspend fun upload(block: suspend () -> SyncOutcome): SyncUpload = try {
        when (val outcome = block()) {
            is SyncOutcome.Uploaded -> SyncUpload(revision = outcome.revision)
            is SyncOutcome.Current -> SyncUpload(revision = outcome.revision, skipped = true, reason = outcome.reason)
            is SyncOutcome.Downloaded -> SyncUpload(revision = outcome.revision, skipped = true, reason = "downloaded_remote_changes")
        }
    } catch (error: SyncConflictException) {
        WorkspaceChanges.conflictDetected()
        SyncUpload(revision = store.revision, skipped = true, conflict = true, reason = error.reason)
    }

    fun exportBackup(password: String): String {
        val document = store.loadDocument() ?: error("There are no local settings to back up yet.")
        return BackupCodec(SyncCrypto.cipher).encode(codec.logical(document), password)
    }

    fun exportConnectionsCsv(): String {
        val document = store.loadDocument() ?: error("There are no local settings to export yet.")
        return ConnectionCsvExporter.export(codec.logical(document))
    }

    fun restoreBackup(text: String, password: String): LocalRestoreResult {
        val restored = preserveLocalOnlyConfig(codec.toLocal(BackupCodec(SyncCrypto.cipher).decode(text, password)), store.loadDocument())
        store.saveDocument(restored)
        val persisted = store.loadDocument() ?: error("The restored backup could not be read from local storage.")
        check(persisted == restored) { "The restored backup was not stored completely." }
        return LocalRestoreResult(
            connections = (persisted["connections"] as? JsonArray)?.size ?: 0,
            clusters = (persisted["clusters"] as? JsonArray)?.size ?: 0
        )
    }

    fun importConnectionsCsv(text: String): CsvImportResult {
        val imported = ConnectionCsvImporter.parse(text) { UUID.randomUUID().toString() }
        val current = store.loadDocument() ?: buildJsonObject {
            put("config", buildJsonObject {})
            put("connections", buildJsonArray {})
        }
        val merged = mergeCsvImport(current, imported) { secrets ->
            codec.toLocal(buildJsonObject {
                put("config", buildJsonObject { put("encrypted_entities", JsonArray(secrets)) })
                put("connections", buildJsonArray {})
            })["config"]!!.jsonObject["encrypted_entities"]!!.jsonArray.map { it.jsonObject }
        }
        store.saveDocument(merged)
        return imported
    }
}

data class SyncDownload(val document: JsonObject, val revision: Int?, val updatedAt: String?)
data class SyncUpload(
    val revision: Int? = null,
    val skipped: Boolean = false,
    val conflict: Boolean = false,
    val reason: String = "uploaded"
)
data class LocalRestoreResult(val connections: Int, val clusters: Int)

private val syncOperationMutex = Mutex()
