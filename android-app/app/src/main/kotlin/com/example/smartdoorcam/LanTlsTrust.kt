package com.example.smartdoorcam

import android.content.Context
import android.net.http.SslCertificate
import android.net.http.SslError
import android.os.Build
import android.webkit.SslErrorHandler
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * Trust-On-First-Use (TOFU) SHA-256 Certificate Pinning exclusively for RFC-1918 Private LAN PC servers.
 * - NEVER weakens TLS verification for any public internet host (e.g. openapi.tuyaeu.com uses system PKI!).
 * - Allows Android `pc_server` / `shared_pc` / `FaceSyncManager` to connect over real TLS 1.3 (`https://192.168.x.x:8787`)
 *   while keeping Android's global `cleartextTrafficPermitted="false"` policy strictly enforced!
 */
object LanTlsTrust {

    private data class CachedLanTls(
        val socketFactory: SSLSocketFactory,
        val hostnameVerifier: HostnameVerifier
    )

    // Reuse SSLSocketFactory + HostnameVerifier per private LAN host so HttpURLConnection
    // preserves TLS 1.3 session resumption and HTTP keep-alive connection pooling across requests.
    private val lanTlsCache = ConcurrentHashMap<String, CachedLanTls>()

    /**
     * Automatically upgrades RFC-1918 private LAN `http://` URLs to `https://` so `pc_server` and
     * `shared_pc` modes use real TLS 1.3 over LAN under `cleartextTrafficPermitted="false"`.
     * Loopback (`127.0.0.1`/`localhost`) and explicit `https://` URLs are preserved as-is.
     */
    fun normalizeLanServerUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase() ?: return trimmed
            val host = uri.host?.lowercase() ?: return trimmed
            if (scheme == "http" && host != "127.0.0.1" && host != "localhost" && host != "::1" &&
                SecurityCrypto.isLoopbackOrPrivateLanHost(host)
            ) {
                "https://" + trimmed.removePrefix("http://").removePrefix("HTTP://")
            } else {
                trimmed
            }
        } catch (_: Exception) {
            trimmed
        }
    }

    fun certSha256Hex(cert: X509Certificate): String {
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest(cert.encoded)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun verifyOrPinLanCert(context: Context, host: String, cert: X509Certificate): Boolean {
        val h = host.trim().lowercase()
        if (!SecurityCrypto.isLoopbackOrPrivateLanHost(h)) return false
        val fp = certSha256Hex(cert)
        val existingPin = SecureCredentialsStore.loadLanTlsPin(context, h)
        if (existingPin.isNullOrBlank()) {
            // First connection to this user-configured LAN PC server: pin SHA-256 inside Android Keystore!
            SecureCredentialsStore.saveLanTlsPin(context, h, fp)
            return true
        }
        return SecurityCrypto.constantTimeEquals(existingPin, fp)
    }

    /**
     * Configures TOFU-pinned LAN TLS ONLY when `conn` is an `HttpsURLConnection` targeting a verified
     * RFC-1918 private LAN IP. Public internet HTTPS connections remain 100% untouched system PKI!
     */
    fun configureConnection(context: Context?, conn: HttpURLConnection, host: String) {
        if (conn !is HttpsURLConnection) return
        val ctx = context?.applicationContext ?: return
        val h = host.trim().lowercase()
        if (!SecurityCrypto.isLoopbackOrPrivateLanHost(h)) return

        val cached = lanTlsCache.computeIfAbsent(h) { targetHost ->
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val leaf = chain?.firstOrNull()
                        ?: throw CertificateException("Empty server certificate chain")
                    if (!verifyOrPinLanCert(ctx, targetHost, leaf)) {
                        throw CertificateException("LAN server TLS certificate fingerprint mismatch for $targetHost")
                    }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslCtx = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(tm), SecureRandom())
            }
            val verifier = HostnameVerifier { hostname, session ->
                val target = hostname.trim().lowercase()
                if (!SecurityCrypto.isLoopbackOrPrivateLanHost(target)) return@HostnameVerifier false
                val leaf = runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
                    ?: return@HostnameVerifier false
                verifyOrPinLanCert(ctx, target, leaf)
            }
            CachedLanTls(sslCtx.socketFactory, verifier)
        }
        conn.sslSocketFactory = cached.socketFactory
        conn.hostnameVerifier = cached.hostnameVerifier
    }

    /**
     * Extracts the lowercase host from a URL string (returns empty string for `data:`, `about:`, or invalid URLs).
     */
    fun extractHost(rawUrl: String?): String {
        if (rawUrl.isNullOrBlank()) return ""
        return runCatching { URI(rawUrl.trim()).host?.lowercase() }.getOrNull().orEmpty()
    }

    /**
     * Selects the authoritative URL for WebView SSL error verification:
     * ALWAYS prefers `errorUrl` (the exact failing resource/frame URL) before `viewUrl`,
     * because `viewUrl` may be `data:...` (from `loadDataWithBaseURL`) or a different page host!
     */
    fun selectSslErrorUrl(errorUrl: String?, viewUrl: String?): String {
        val err = errorUrl?.trim().orEmpty()
        if (err.isNotEmpty() && extractHost(err).isNotEmpty()) return err
        val vw = viewUrl?.trim().orEmpty()
        if (vw.isNotEmpty() && extractHost(vw).isNotEmpty()) return vw
        return err.ifEmpty { vw }
    }

    fun getLanTlsPin(context: Context, urlOrHost: String): String? {
        val h = extractHost(urlOrHost).ifEmpty { urlOrHost.trim().lowercase() }
        if (h.isEmpty()) return null
        return SecureCredentialsStore.loadLanTlsPin(context, h)
    }

    fun resetLanTlsPin(context: Context, urlOrHost: String) {
        val h = extractHost(urlOrHost).ifEmpty { urlOrHost.trim().lowercase() }
        if (h.isNotEmpty()) {
            lanTlsCache.remove(h)
            SecureCredentialsStore.clearLanTlsPin(context, h)
        }
    }

    fun resetAllLanTlsPins(context: Context) {
        lanTlsCache.clear()
        SecureCredentialsStore.clearAllLanTlsPins(context)
    }

    /**
     * WebView SSL error handler: strictly cancels ALL public/unpinned TLS errors, and allows
     * ONLY verified TOFU-pinned RFC-1918 LAN PC certificates.
     */
    fun handleWebViewSslError(
        context: Context,
        url: String?,
        error: SslError?,
        handler: SslErrorHandler
    ) {
        val authoritativeUrl = selectSslErrorUrl(error?.url, url)
        val targetHost = extractHost(authoritativeUrl)
        if (!SecurityCrypto.isLoopbackOrPrivateLanHost(targetHost)) {
            handler.cancel()
            return
        }
        val x509 = extractX509(error?.certificate)
        if (x509 != null && verifyOrPinLanCert(context.applicationContext, targetHost, x509)) {
            handler.proceed()
        } else {
            handler.cancel()
        }
    }

    private fun extractX509(sslCert: SslCertificate?): X509Certificate? {
        if (sslCert == null) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            sslCert.x509Certificate?.let { return it }
        }
        return runCatching {
            val bundle = SslCertificate.saveState(sslCert)
            val bytes = bundle.getByteArray("x509-certificate") ?: return null
            CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(bytes)) as? X509Certificate
        }.getOrNull()
    }
}
