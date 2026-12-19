package sols.sync.network.tls

import sols.sync.network.SocketTuning
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * TLS client for talking to the desktop.
 *
 * The desktop uses a self-signed certificate, so there is no CA chain to validate.
 * Instead the certificate's SHA-256 fingerprint is pinned:
 *
 *  - While pairing (`pinned == null`) any certificate is accepted *for the handshake
 *    only*; the fingerprint is returned so it can be bound into the pairing code the
 *    user compares on both screens. Nothing secret is sent on such a connection.
 *  - Once paired, the stored fingerprint is required on every connection.
 */
object PinnedTls {
    class Connection(val socket: SSLSocket, val fingerprint: ByteArray)

    class PinMismatchException :
        SSLHandshakeException("Desktop certificate does not match the one saved when pairing")

    fun sha256Hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun hexToBytes(hex: String): ByteArray? {
        if (hex.isEmpty() || hex.length % 2 != 0) return null
        return try {
            ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        } catch (_: NumberFormatException) {
            null
        }
    }

    @Throws(Exception::class)
    fun connect(host: String, port: Int, timeoutMs: Int, pinned: ByteArray?): Connection {
        var seen: ByteArray? = null
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                throw CertificateException("Client certificates are not accepted")
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (chain.isEmpty()) throw CertificateException("Empty certificate chain")
                val fingerprint = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
                seen = fingerprint
                if (pinned != null && !MessageDigest.isEqual(pinned, fingerprint)) {
                    throw CertificateException("Pinned certificate mismatch")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf(trustManager), SecureRandom())

        val raw = Socket()
        try {
            raw.connect(InetSocketAddress(host, port), timeoutMs)
            raw.soTimeout = timeoutMs
            // Must happen on the plain socket, before it is wrapped in TLS.
            SocketTuning.enableKeepAlive(raw)
            val ssl = context.socketFactory.createSocket(raw, host, port, true) as SSLSocket
            val supported = ssl.supportedProtocols.toSet()
            ssl.enabledProtocols = listOf("TLSv1.3", "TLSv1.2").filter { it in supported }.toTypedArray()
            try {
                ssl.startHandshake()
            } catch (e: Exception) {
                val fp = seen
                if (pinned != null && fp != null && !MessageDigest.isEqual(pinned, fp)) {
                    throw PinMismatchException()
                }
                throw e
            }
            return Connection(ssl, seen ?: throw SSLHandshakeException("No server certificate"))
        } catch (e: Exception) {
            try { raw.close() } catch (_: Exception) {}
            throw e
        }
    }
}
