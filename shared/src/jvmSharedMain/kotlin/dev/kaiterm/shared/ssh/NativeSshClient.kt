package dev.kaiterm.shared.ssh

import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * JNI bridge to libssh2. Shared between Android (native lib bundled in the APK, loaded via
 * System.loadLibrary) and JVM desktop (native lib shipped as a classpath resource under
 * /macos/, /linux/ or /windows/, since desktop has no APK-style native-lib packaging, extracted to a temp
 * file and loaded via System.load instead). Tries the Android path first; falls back to the
 * desktop resource-extraction path only if that fails, so this one class works unmodified on both.
 */
open class NativeSshClient {
    companion object {
        val available: Boolean = runCatching {
            try {
                System.loadLibrary("ssh2-jni")
            } catch (linkError: UnsatisfiedLinkError) {
                val osName = System.getProperty("os.name").orEmpty()
                val (resourcePath, suffix) = when {
                    osName.startsWith("Mac", ignoreCase = true) -> "/macos/libkaiterm-ssh2.dylib" to ".dylib"
                    osName.startsWith("Linux", ignoreCase = true) -> "/linux/libkaiterm-ssh2.so" to ".so"
                    osName.startsWith("Windows", ignoreCase = true) -> "/windows/libkaiterm-ssh2.dll" to ".dll"
                    else -> throw linkError
                }
                val resource = NativeSshClient::class.java.getResourceAsStream(resourcePath) ?: throw linkError
                val library = Files.createTempFile("kaiterm-ssh2-jni", suffix)
                resource.use { Files.copy(it, library, StandardCopyOption.REPLACE_EXISTING) }
                library.toFile().deleteOnExit()
                System.load(library.toString())
            }
        }.isSuccess
    }

    open external fun createSession(): Long
    open external fun connect(
        sessionPtr: Long,
        host: String,
        port: Int,
        user: String,
        timeoutSeconds: Int,
        compression: Boolean,
        forceSelectedAuthentication: Boolean,
        publicKeyAuthentication: Boolean,
        optionNames: Array<String>,
        optionValues: Array<String>,
        proxyHost: String,
        proxyPort: Int,
        proxyUser: String,
        proxyPassword: String?,
        proxyPrivateKey: String?,
        proxyPassphrase: String?,
        proxyAgentAuthentication: Boolean,
        proxyTimeoutSeconds: Int,
        proxyCompression: Boolean,
        proxyForceSelectedAuthentication: Boolean,
        proxyOptionNames: Array<String>,
        proxyOptionValues: Array<String>,
        proxyHostKeyCheck: ProxyHostKeyCheck?
    ): Int
    open external fun getFingerprint(sessionPtr: Long): String?
    open external fun authenticatePassword(sessionPtr: Long, user: String, pass: String): Int
    open external fun authenticatePublicKey(sessionPtr: Long, user: String, privateKey: String, passphrase: String?): Int
    open external fun authenticateAgent(sessionPtr: Long, user: String): Int
    open external fun openDirectChannel(sessionPtr: Long, host: String, port: Int): Long
    open external fun openRemoteListener(sessionPtr: Long, bindHost: String, bindPort: Int): Long
    open external fun acceptRemoteChannel(listenerPtr: Long): Long
    open external fun closeRemoteListener(listenerPtr: Long)
    open external fun openChannel(sessionPtr: Long): Long
    open external fun requestPty(channelPtr: Long, term: String, cols: Int, rows: Int): Int
    open external fun shell(channelPtr: Long): Int
    open external fun execute(channelPtr: Long, command: String): Int
    open external fun openSftp(sessionPtr: Long): Long
    open external fun listSftpDirectory(sftpPtr: Long, path: String): Array<String>
    open external fun closeSftp(sftpPtr: Long)
    open external fun openSftpFile(sftpPtr: Long, path: String, write: Boolean): Long
    open external fun readSftpFile(filePtr: Long, buffer: ByteArray): Int
    open external fun writeSftpFile(filePtr: Long, buffer: ByteArray, length: Int): Int
    open external fun closeSftpFile(filePtr: Long)
    open external fun makeSftpDirectory(sftpPtr: Long, path: String): Int
    open external fun removeSftpDirectory(sftpPtr: Long, path: String): Int
    open external fun removeSftpFile(sftpPtr: Long, path: String): Int
    open external fun renameSftp(sftpPtr: Long, from: String, to: String): Int
    open external fun chmodSftp(sftpPtr: Long, path: String, mode: Int): Int
    open external fun realpathSftp(sftpPtr: Long, path: String): String?
    open external fun sftpError(sftpPtr: Long): String
    open external fun readChannel(channelPtr: Long, buffer: ByteArray): Int
    open external fun writeChannel(channelPtr: Long, buffer: ByteArray): Int
    open external fun resizePty(channelPtr: Long, cols: Int, rows: Int): Int
    open external fun closeChannel(channelPtr: Long)
    open external fun freeSession(sessionPtr: Long)
    open external fun getError(sessionPtr: Long): String
}

/** Called from native code with the jump host's SHA-256 key fingerprint, before the app authenticates to it. */
fun interface ProxyHostKeyCheck {
    fun verify(fingerprint: String): Boolean
}
