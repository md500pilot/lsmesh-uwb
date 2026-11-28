package com.lsmesh.uwbstaging

import android.net.Network
import android.os.SystemClock
import org.json.JSONObject
import java.net.URL
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

internal class WifiBackhaul(endpoint: String, fingerprint: String, private val token: String) {
    private val url = URL(endpoint)
    private val pin = fingerprint.lowercase().replace(":", "")
    init {
        require(url.protocol == "https" && url.userInfo == null && url.query == null &&
            url.ref == null && url.path == "/v1/backhaul")
        val parts = url.host.split('.')
        val local = parts.mapNotNull(String::toIntOrNull)
        require(parts.size == 4)
        require(local.size == 4 && local.all { it in 0..255 } &&
            (local[0] == 10 || local[0] == 172 && local[1] in 16..31 ||
                local[0] == 192 && local[1] == 168))
        require(pin.matches(Regex("[0-9a-f]{64}")) && token.matches(Regex("[0-9a-fA-F]{64}")))
    }

    private val ssl = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificates are unsupported")
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val cert = chain?.firstOrNull() ?: throw CertificateException("No certificate")
                cert.checkValidity()
                val actual = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
                if (!MessageDigest.isEqual(actual.toByteArray(), pin.toByteArray()))
                    throw CertificateException("Certificate fingerprint mismatch")
            }
        }), null)
    }

    data class Timing(val roundTripMs: Long, val hostMinusHandsetMs: Long)

    fun exchange(network: Network, body: JSONObject): Timing {
        val conn = network.openConnection(url, java.net.Proxy.NO_PROXY) as HttpsURLConnection
        try {
            conn.sslSocketFactory = ssl.socketFactory
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 2000
            conn.readTimeout = 2000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Content-Type", "application/json")
            val start = SystemClock.elapsedRealtime()
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            check(conn.responseCode == 200)
            val timing = conn.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            val end = SystemClock.elapsedRealtime()
            val received = timing.getLong("receivedMs")
            val sent = timing.getLong("sentMs")
            check(sent >= received && sent - received <= end - start + 1)
            return Timing((end - start - (sent - received)).coerceAtLeast(0),
                (received + sent) / 2L - (start + end) / 2L)
        } finally {
            conn.disconnect()
        }
    }
}
