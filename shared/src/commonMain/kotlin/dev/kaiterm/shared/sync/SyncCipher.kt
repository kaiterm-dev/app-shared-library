@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package dev.kaiterm.shared.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

/** The few cryptographic primitives sync needs, supplied by each platform (javax.crypto, CryptoKit...). */
interface CryptoPlatform {
    /** PBKDF2-HMAC-SHA256 of [password] (UTF-8) with [salt], 32 bytes long. */
    @Throws(Exception::class) fun pbkdf2Sha256(password: ByteArray, salt: ByteArray, iterations: Int): ByteArray
    /** AES-256-GCM; the result is the ciphertext followed by the 16-byte tag. */
    @Throws(Exception::class) fun aesGcmEncrypt(key: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray
    @Throws(Exception::class) fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, ciphertextAndTag: ByteArray): ByteArray
    @Throws(Exception::class) fun randomBytes(count: Int): ByteArray
    @Throws(Exception::class) fun sha256(data: ByteArray): ByteArray
}

/** The sync and secret encryption formats (aes-256-gcm over pbkdf2-sha256), one implementation for every platform. */
class SyncCipher(private val platform: CryptoPlatform) {
    fun sha256(data: ByteArray) = platform.sha256(data)

    fun encrypt(settings: JsonObject, passphrase: String, saltBase64: String): JsonObject {
        require(passphrase.length >= 8) { "Sync passphrase must be at least 8 characters." }
        val iv = platform.randomBytes(12)
        val encrypted = platform.aesGcmEncrypt(deriveKey(passphrase, decode(saltBase64)), iv, settings.toString().encodeToByteArray())
        return buildJsonObject {
            put("version", 1)
            put("cipher", "aes-256-gcm")
            put("kdf", buildJsonObject { put("name", "pbkdf2-sha256"); put("iterations", ITERATIONS); put("salt", saltBase64) })
            put("iv", encode(iv))
            put("tag", encode(encrypted.copyOfRange(encrypted.size - 16, encrypted.size)))
            put("data", encode(encrypted.copyOfRange(0, encrypted.size - 16)))
        }
    }

    fun decrypt(blob: JsonObject, passphrase: String): JsonObject {
        require(blob["version"]?.jsonPrimitive?.int == 1 && blob["cipher"]?.jsonPrimitive?.content == "aes-256-gcm") { "Unsupported sync blob format." }
        require(passphrase.length >= 8) { "Sync passphrase must be at least 8 characters." }
        val kdf = blob.getValue("kdf").jsonObject
        require(kdf["name"]?.jsonPrimitive?.content == "pbkdf2-sha256" && kdf["iterations"]?.jsonPrimitive?.int == ITERATIONS) { "Unsupported sync key derivation format." }
        val encrypted = decode(blob.getValue("data").jsonPrimitive.content) + decode(blob.getValue("tag").jsonPrimitive.content)
        val plaintext = platform.aesGcmDecrypt(deriveKey(passphrase, decode(kdf.getValue("salt").jsonPrimitive.content)), decode(blob.getValue("iv").jsonPrimitive.content), encrypted)
        return Json.parseToJsonElement(plaintext.decodeToString()).jsonObject
    }

    fun encryptSecret(value: String, passphrase: String): JsonObject {
        val salt = platform.randomBytes(16)
        val iv = platform.randomBytes(12)
        val encrypted = platform.aesGcmEncrypt(deriveKey(passphrase, salt), iv, value.encodeToByteArray())
        return buildJsonObject {
            put("__kaiterm_secret", true)
            put("version", 1)
            put("cipher", "aes-256-gcm")
            put("kdf", buildJsonObject { put("name", "pbkdf2-sha256"); put("iterations", ITERATIONS); put("salt", encode(salt)) })
            put("iv", encode(iv))
            put("tag", encode(encrypted.copyOfRange(encrypted.size - 16, encrypted.size)))
            put("data", encode(encrypted.copyOfRange(0, encrypted.size - 16)))
        }
    }

    fun decryptSecret(secret: JsonObject, passphrase: String): String {
        require(secret["__kaiterm_secret"]?.jsonPrimitive?.content == "true") { "Unsupported secret format." }
        val kdf = secret.getValue("kdf").jsonObject
        require(kdf["name"]?.jsonPrimitive?.content == "pbkdf2-sha256" && kdf["iterations"]?.jsonPrimitive?.int == ITERATIONS) { "Unsupported secret key derivation format." }
        val encrypted = decode(secret.getValue("data").jsonPrimitive.content) + decode(secret.getValue("tag").jsonPrimitive.content)
        return platform.aesGcmDecrypt(deriveKey(passphrase, decode(kdf.getValue("salt").jsonPrimitive.content)), decode(secret.getValue("iv").jsonPrimitive.content), encrypted).decodeToString()
    }

    /** The backup file's whole-file encryption key (a different iteration count from sync). */
    fun backupKey(password: String, salt: ByteArray): ByteArray = platform.pbkdf2Sha256(password.encodeToByteArray(), salt, BACKUP_ITERATIONS)
    fun decryptBackupFile(key: ByteArray, iv: ByteArray, ciphertextAndTag: ByteArray): ByteArray = platform.aesGcmDecrypt(key, iv, ciphertextAndTag)

    private fun deriveKey(passphrase: String, salt: ByteArray) = platform.pbkdf2Sha256(passphrase.encodeToByteArray(), salt, ITERATIONS)

    companion object {
        const val ITERATIONS = 300_000
        const val BACKUP_ITERATIONS = 600_000
        fun encode(value: ByteArray): String = Base64.encode(value)
        fun decode(value: String): ByteArray = Base64.decode(value)
    }
}

/** Account server requests; the desktop and Android use HTTP from the JVM, iOS its own URLSession. */
interface AccountTransport {
    /** Posts [action] with [body]; failures throw [AccountException] carrying the HTTP status. */
    suspend fun request(action: String, body: JsonObject, token: String?): JsonObject
}

class AccountException(val status: Int, override val message: String) : Exception(message)
