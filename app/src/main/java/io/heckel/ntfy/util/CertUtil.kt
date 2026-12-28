package io.heckel.ntfy.util

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
import io.heckel.ntfy.db.ClientCertificate
import io.heckel.ntfy.db.Repository
import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.X509TrustManager

/** TLS настраивается для фактического адреса; ошибки обязательных сертификатов запрещают запрос. */
class CertUtil private constructor(context: Context) {
    private val appContext: Context = context.applicationContext
    private val repository: Repository by lazy { Repository.getInstance(appContext) }

    /** Повреждённые pin и PKCS#12 не заменяются системным доверием или отсутствием mTLS. */
    suspend fun withTLSConfig(builder: OkHttpClient.Builder, baseUrl: String): OkHttpClient.Builder {
        val pinnedCert = repository.getTrustedCertificate(baseUrl)?.let {
            try {
                parsePemCertificate(it.pem).also { certificate -> certificate.checkValidity() }
            } catch (_: Exception) {
                throw SSLException("Не удалось прочитать действующий доверенный сертификат")
            }
        }
        val clientCertKeyManagers = repository.getClientCertificate(baseUrl)?.let { clientCertKeyManagers(it) }
        if (pinnedCert == null && clientCertKeyManagers == null) return builder
        val trustManager = if (pinnedCert != null) pinnedCertTrustManager(pinnedCert) else systemTrustManager()
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(clientCertKeyManagers, arrayOf<TrustManager>(trustManager), SecureRandom())
        }
        builder.sslSocketFactory(sslContext.socketFactory, trustManager)
        if (pinnedCert != null) {
            // Исключение имени разрешено только для проверенного точного pin, выбранного по адресу.
            builder.hostnameVerifier(pinnedHostnameVerifier(pinnedCert))
        }
        return builder
    }

    /**
     * Fetch the server certificate without trusting it.
     * Used to display certificate details before user decides to trust.
     */
    fun fetchServerCertificate(baseUrl: String): X509Certificate? {
        var capturedCert: X509Certificate? = null
        val trustManager = capturingTrustManager { capturedCert = it }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), null)
        }
        try {
            val url = URL(baseUrl)
            val host = url.host
            val port = when {
                url.port != -1 -> url.port
                url.protocol == "https" -> 443
                else -> 80
            }

            val socket = sslContext.socketFactory.createSocket(host, port) as SSLSocket
            socket.soTimeout = 10_000
            try {
                socket.startHandshake()
            } catch (_: Exception) {
                // expected
            } finally {
                socket.close()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch certificate from $baseUrl", e)
        }

        return capturedCert
    }

    /** Загружает обязательный закрытый ключ mTLS; ошибка прекращает настройку клиента. */
    private fun clientCertKeyManagers(clientCert: ClientCertificate): Array<KeyManager> {
        try {
            val p12Data = Base64.decode(clientCert.p12Base64, Base64.DEFAULT)
            val keyStore = KeyStore.getInstance("PKCS12").apply {
                ByteArrayInputStream(p12Data).use { load(it, clientCert.password.toCharArray()) }
            }
            val aliases = keyStore.aliases().toList().filter { keyStore.isKeyEntry(it) }
            require(aliases.isNotEmpty()) { "В PKCS#12 отсутствует закрытый ключ" }
            aliases.forEach { alias ->
                require(keyStore.getKey(alias, clientCert.password.toCharArray()) is java.security.PrivateKey) {
                    "В PKCS#12 отсутствует закрытый ключ сертификата"
                }
                val chain = requireNotNull(keyStore.getCertificateChain(alias)) { "В PKCS#12 отсутствует цепочка сертификатов" }
                require(chain.isNotEmpty()) { "В PKCS#12 отсутствует цепочка сертификатов" }
                chain.forEach { (it as X509Certificate).checkValidity() }
            }
            return KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, clientCert.password.toCharArray())
            }.keyManagers.also { require(it.isNotEmpty()) { "Не найден менеджер ключей mTLS" } }
        } catch (_: Exception) {
            throw SSLException("Не удалось загрузить клиентский сертификат PKCS#12 или его закрытый ключ")
        }
    }

    /**
     * Create a trust manager that uses the system trust store.
     */
    private fun systemTrustManager(): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(null as KeyStore?)
        }
        return tmf.trustManagers.first { it is X509TrustManager } as X509TrustManager
    }

    /**
     * Create a trust manager that captures the server certificate and then throws an exception.
     * Used to inspect certificates before deciding to trust them.
     */
    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private fun capturingTrustManager(onCertificate: (X509Certificate) -> Unit): X509TrustManager {
        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (!chain.isNullOrEmpty()) onCertificate(chain[0])
                throw SSLException("Сертификат получен для просмотра")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
    }

    /**
     * Create a trust manager that ONLY trusts the exact pinned certificate.
     * This implements strict certificate pinning - system CAs are not trusted.
     */
    @SuppressLint("CustomX509TrustManager")
    private fun pinnedCertTrustManager(pinnedCert: X509Certificate): X509TrustManager {
        val pinnedFingerprint = calculateFingerprint(pinnedCert)
        return object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(pinnedCert)

            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Проверка клиентского сертификата этим менеджером доверия не поддерживается")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Пустая цепочка сертификатов")
                }
                val serverCert = chain[0]
                val serverFingerprint = calculateFingerprint(serverCert)
                if (serverFingerprint != pinnedFingerprint) {
                    throw CertificateException(
                        "Отпечаток сертификата не совпадает с доверенным"
                    )
                }
                serverCert.checkValidity()
            }
        }
    }

    /** Ручное исключение имени ограничено тем же сертификатом, который проверяет trust manager. */
    private fun pinnedHostnameVerifier(pinnedCert: X509Certificate): HostnameVerifier {
        val fingerprint = calculateFingerprint(pinnedCert)
        return HostnameVerifier { _, session ->
            try {
                val peer = session.peerCertificates.firstOrNull() as? X509Certificate
                peer != null && calculateFingerprint(peer) == fingerprint && run { peer.checkValidity(); true }
            } catch (_: Exception) {
                false
            }
        }
    }

    companion object {
        private const val TAG = "NtfyCertUtil"

        @Volatile
        @SuppressLint("StaticFieldLeak")
        private var instance: CertUtil? = null

        fun getInstance(context: Context): CertUtil =
            instance ?: synchronized(this) { instance ?: CertUtil(context).also { instance = it } }

        fun calculateFingerprint(cert: X509Certificate): String {
            val md = MessageDigest.getInstance("SHA-256")
            val digest = md.digest(cert.encoded)
            return digest.joinToString(":") { "%02X".format(it) }
        }

        fun parsePemCertificate(pem: String): X509Certificate {
            val factory = CertificateFactory.getInstance("X.509")
            return factory.generateCertificate(pem.byteInputStream()) as X509Certificate
        }

        fun encodeCertificateToPem(cert: X509Certificate): String {
            val base64 = Base64.encodeToString(cert.encoded, Base64.NO_WRAP)
            return buildString {
                append("-----BEGIN CERTIFICATE-----\n")
                var i = 0
                while (i < base64.length) {
                    val end = minOf(i + 64, base64.length)
                    append(base64.substring(i, end))
                    append("\n")
                    i += 64
                }
                append("-----END CERTIFICATE-----")
            }
        }

        fun parsePkcs12Certificate(p12Base64: String, password: String): X509Certificate {
            val p12Data = Base64.decode(p12Base64, Base64.DEFAULT)
            val keyStore = KeyStore.getInstance("PKCS12")
            ByteArrayInputStream(p12Data).use { keyStore.load(it, password.toCharArray()) }
            val alias = keyStore.aliases().nextElement()
            return keyStore.getCertificate(alias) as X509Certificate
        }
    }
}
