package dev.kaiterm.shared.sync

import kotlinx.serialization.json.JsonObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** javax.crypto behind the shared [CryptoPlatform]. */
object JvmCryptoPlatform : CryptoPlatform {
    private val random = SecureRandom()

    override fun pbkdf2Sha256(password: ByteArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(String(password, Charsets.UTF_8).toCharArray(), salt, iterations, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
    }

    override fun aesGcmEncrypt(key: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }.doFinal(plaintext)

    override fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, ciphertextAndTag: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }.doFinal(ciphertextAndTag)

    override fun randomBytes(count: Int) = ByteArray(count).also(random::nextBytes)
    override fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
}

/** The sync cipher for Android and the desktop app (same formats as every other platform). */
object SyncCrypto {
    val cipher = SyncCipher(JvmCryptoPlatform)

    fun encrypt(settings: JsonObject, passphrase: CharArray, saltBase64: String) = cipher.encrypt(settings, String(passphrase), saltBase64)
    fun decrypt(blob: JsonObject, passphrase: CharArray) = cipher.decrypt(blob, String(passphrase))
    fun encryptSecret(value: String, passphrase: CharArray) = cipher.encryptSecret(value, String(passphrase))
    fun decryptSecret(secret: JsonObject, passphrase: CharArray) = cipher.decryptSecret(secret, String(passphrase))
}
