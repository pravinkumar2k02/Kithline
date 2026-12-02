package app.kithline.network

import app.kithline.common.Bytes
import app.kithline.common.toHex
import app.kithline.protocol.ServerAddress
import java.net.URI
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import okhttp3.OkHttpClient

/** Raised inside the TLS handshake when the pin does not match. */
internal class PinMismatchException : CertificateException("certificate pin mismatch")

object HttpClients {
    private val LOOPBACK = setOf("localhost", "127.0.0.1", "::1", "[::1]")

    /**
     * With a fingerprint, the connection is accepted only for exactly that certificate, whoever
     * signed it. Without one, the platform's certificate authorities and host name checks apply.
     * Plain HTTP is refused except to this device itself.
     */
    fun forServer(address: ServerAddress, allowCleartext: Boolean = false): OkHttpClient {
        val uri = URI(address.url)
        require(uri.scheme == "https" || allowCleartext || uri.host in LOOPBACK) { "plain HTTP is not allowed" }
        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .pingInterval(25, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
        val pin = address.certificateSha256 ?: return builder.build()
        val trust = PinTrustManager(pin)
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trust), null) }
        return builder
            .sslSocketFactory(context.socketFactory, trust)
            .hostnameVerifier { _, session ->
                val leaf = session.peerCertificates.firstOrNull() as? X509Certificate
                leaf != null && trust.matches(leaf)
            }
            .build()
    }

    private class PinTrustManager(private val pin: String) : X509TrustManager {
        fun matches(certificate: X509Certificate) = Bytes.sha256(certificate.encoded).toHex() == pin

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val leaf = chain.firstOrNull() ?: throw PinMismatchException()
            if (!matches(leaf)) throw PinMismatchException()
            leaf.checkValidity()
        }

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException("not a server")

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
