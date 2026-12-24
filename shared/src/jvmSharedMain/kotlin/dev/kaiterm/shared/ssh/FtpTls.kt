package dev.kaiterm.shared.ssh

import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * TLS for explicit FTPS (RFC 4217). Servers rarely have certificates a client can verify against a CA (and
 * the name often does not match), so the certificate is pinned the way an SSH host key is: [verifyCertificate]
 * receives its SHA-256 fingerprint and decides whether to trust it (the app remembers accepted ones).
 *
 * Data connections are wrapped with the *control* connection's host and port so the JDK resumes the control
 * connection's TLS session; servers that insist on session reuse (vsftpd by default) refuse a fresh handshake.
 */
internal class FtpTls(
    private val host: String,
    private val controlPort: Int,
    verifyCertificate: (fingerprint: String) -> Boolean
) {
    private val context: SSLContext = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf<TrustManager>(PinnedCertificateTrustManager(verifyCertificate)), null)
    }

    fun wrap(plain: Socket): SSLSocket {
        val secure = context.socketFactory.createSocket(plain, host, controlPort, true) as SSLSocket
        secure.useClientMode = true
        secure.soTimeout = plain.soTimeout
        secure.startHandshake()
        return secure
    }
}

private class PinnedCertificateTrustManager(private val verify: (String) -> Boolean) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException("Client certificates are not used.")

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val certificate = chain.firstOrNull() ?: throw CertificateException("The server sent no certificate.")
        val fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(certificate.encoded))
        if (!verify(fingerprint)) throw CertificateException("The server's certificate was not trusted.")
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
