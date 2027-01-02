package me.manga.kira.presentation.common.componants.images

import coil3.network.NetworkFetcher
import coil3.network.okhttp.asNetworkClient
import me.manga.kira.data.remote.ktor.sharedBaseOkHttpClient
import me.manga.kira.sources.runtime.ConfigHostTrust
import okhttp3.OkHttpClient
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/**
 * Android's HTTP/TLS policy with explicit redirect header sanitization and Reader progress.
 *
 * Derives Coil's OkHttp client from [sharedBaseOkHttpClient] so all Android HTTP traffic shares
 * one `ConnectionPool` and `Dispatcher`. Coil's `*.s3.wasabisys.com` `hostnameVerifier` and
 * explicit `cache(null)` remain strictly isolated to this Coil child client — never attached to
 * the shared base client used for backend/catalog/auth/complaint traffic.
 */
actual fun platformNetworkFetcherFactory(hostTrust: ConfigHostTrust?): NetworkFetcher.Factory? {
    val client = buildAndroidCoilOkHttpClient(sharedBaseOkHttpClient())
    return NetworkFetcher.Factory(networkClient = { wrapCoilNetworkClient(client.asNetworkClient(), hostTrust) })
}

actual fun platformCoilMemoryCacheMaxBytes(): Long? = null

internal fun buildAndroidCoilOkHttpClient(baseClient: OkHttpClient = sharedBaseOkHttpClient()): OkHttpClient =
    baseClient
        .newBuilder()
        .cache(null)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(READ_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
        .hostnameVerifier { hostname, session ->
            if (hostname.endsWith(".s3.wasabisys.com")) {
                runCatching {
                    val leaf = session.peerCertificates.firstOrNull() as? X509Certificate
                    leaf != null && certificateMatchesWasabi(leaf)
                }.getOrDefault(false)
            } else {
                HttpsURLConnection.getDefaultHostnameVerifier().verify(hostname, session)
            }
        }.build()

private const val CONNECT_TIMEOUT_SECONDS = 30L
private const val READ_WRITE_TIMEOUT_SECONDS = 60L
private const val PING_INTERVAL_SECONDS = 15L
private const val SAN_DNS_TYPE = 2

private val WASABI_S3_NAME_REGEX =
    Regex("""^(?:\*\.)?s3(?:\.[a-z0-9-]+)?\.wasabisys\.com$""")

internal fun certificateMatchesWasabi(cert: X509Certificate): Boolean {
    fun isWasabiS3Name(raw: String?): Boolean {
        val name = raw?.trim()?.lowercase()?.removeSuffix(".") ?: return false
        return WASABI_S3_NAME_REGEX.matches(name)
    }
    val dnsSans =
        runCatching { cert.subjectAlternativeNames }
            .getOrNull()
            .orEmpty()
            .filter { (it.getOrNull(0) as? Int) == SAN_DNS_TYPE }
            .mapNotNull { it.getOrNull(1) as? String }
    // RFC 6125 §6.4.4: never fall back to CN when DNS SANs are present.
    if (dnsSans.isNotEmpty()) {
        return dnsSans.any(::isWasabiS3Name)
    }
    val cn =
        cert.subjectX500Principal.name
            .splitToSequence(',')
            .map { it.trim() }
            .firstOrNull { it.startsWith("CN=", ignoreCase = true) }
            ?.substringAfter('=')
    return isWasabiS3Name(cn)
}
