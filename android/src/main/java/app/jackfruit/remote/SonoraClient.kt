package app.jackfruit.remote

import android.content.SharedPreferences
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Proxy
import java.net.URL
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

internal class SonoraClient private constructor(
    private val host: String,
    private val port: Int,
    private val pin: String,
    private val token: String?,
) {
    class HttpError(val status: Int) : IOException("HTTP $status")

    init {
        require(IP.matches(host) && host.split('.').all { it.toInt() <= 255 })
        require(port in 1..65535 && PIN.matches(pin) && (token == null || TOKEN.matches(token)))
    }

    private val sockets = SSLContext.getInstance("TLS").apply {
        val expected = pin.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val trust = object : X509TrustManager {
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String) {
                val cert = chain?.firstOrNull() ?: throw CertificateException("Missing bridge certificate")
                val actual = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                if (!MessageDigest.isEqual(expected, actual)) throw CertificateException("Bridge certificate changed")
                cert.checkValidity()
            }

            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
                throw CertificateException("Client authentication is unsupported")
            }

            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        init(null, arrayOf(trust), null)
    }.socketFactory

    val address get() = "$host:$port"

    fun save(prefs: SharedPreferences) {
        prefs.edit().putString("host", host).putInt("port", port)
            .putString("pin", pin).putString("token", token).apply()
    }

    fun state() = request("/v1/state")

    fun command(name: String, arguments: Map<String, Any> = emptyMap()) {
        request("/v1/command", JSONObject(arguments).put("name", name))
    }

    private fun connection(path: String) =
        (URL("https", host, port, path).openConnection(Proxy.NO_PROXY) as HttpsURLConnection).apply {
            sslSocketFactory = sockets
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = 3000
            readTimeout = 18000
            setRequestProperty("Connection", "close")
            token?.let { setRequestProperty("Authorization", "Bearer $it") }
        }

    fun audio() = connection("/v1/audio.wav").apply {
        readTimeout = 6000
        setRequestProperty("Accept", "audio/wav")
    }

    private fun request(path: String, body: JSONObject? = null): JSONObject {
        val connection = connection(path)
        try {
            with(connection) {
                setRequestProperty("Accept", "application/json")
                if (body != null) {
                    val data = body.toString().toByteArray()
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setFixedLengthStreamingMode(data.size)
                    outputStream.use { it.write(data) }
                }
                val status = responseCode
                if (status != 200) throw HttpError(status)
                return inputStream.use { input ->
                    val bytes = ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (bytes.size() + count > 512 * 1024) throw IOException("Oversized response")
                        bytes.write(buffer, 0, count)
                    }
                    JSONObject(bytes.toString("UTF-8"))
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private val IP = Regex("""[0-9]{1,3}(\.[0-9]{1,3}){3}""")
        private val PIN = Regex("[0-9a-f]{64}")
        private val TOKEN = Regex("[A-Za-z0-9_-]{43}")

        fun pair(qr: String): SonoraClient {
            val parts = qr.split(':')
            require(parts.size == 6 && parts[0] == "jackfruit" && parts[1] == "1")
            require(parts[3].matches(Regex("[0-9]{1,5}")) && TOKEN.matches(parts[5]))
            val endpoint = SonoraClient(parts[2], parts[3].toInt(), parts[4], null)
            val result = endpoint.request("/v1/pair", JSONObject().put("code", parts[5]))
            return SonoraClient(endpoint.host, endpoint.port, endpoint.pin, result.getString("token"))
        }

        fun restore(prefs: SharedPreferences): SonoraClient? {
            val token = prefs.getString("token", null) ?: return null
            return try {
                SonoraClient(prefs.getString("host", null).orEmpty(), prefs.getInt("port", 0),
                    prefs.getString("pin", null).orEmpty(), token)
            } catch (_: IllegalArgumentException) {
                prefs.edit().clear().apply()
                null
            }
        }
    }
}
