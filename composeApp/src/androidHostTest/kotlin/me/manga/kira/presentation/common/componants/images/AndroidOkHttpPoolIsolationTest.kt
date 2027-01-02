package me.manga.kira.presentation.common.componants.images

import me.manga.kira.data.remote.ktor.sharedBaseOkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.math.BigInteger
import java.security.Principal
import java.security.PublicKey
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSession
import javax.security.auth.x500.X500Principal

/**
 * Verifies Phase 4 Android OkHttp pool sharing and strict Wasabi hostnameVerifier isolation:
 * - Coil's derived OkHttpClient shares `ConnectionPool` and `Dispatcher` with `sharedBaseOkHttpClient()`.
 * - Coil's child client explicitly enforces `cache == null` and disables auto-redirects.
 * - The `*.s3.wasabisys.com` `hostnameVerifier` is strictly isolated to Coil's child client — NEVER
 *   attached to `sharedBaseOkHttpClient()` used by Ktor backend/catalog/auth/complaint traffic.
 */
class AndroidOkHttpPoolIsolationTest {
    @Test
    fun coilClientSharesPoolAndDispatcherWhileIsolatingWasabiVerifierAndZeroCache() {
        val base = sharedBaseOkHttpClient()
        val coil = buildAndroidCoilOkHttpClient(base)

        assertSame(base.connectionPool, coil.connectionPool)
        assertSame(base.dispatcher, coil.dispatcher)
        assertNull(base.cache)
        assertNull(coil.cache)
        assertFalse(coil.followRedirects)
        assertFalse(coil.followSslRedirects)
        assertNotSame(base.hostnameVerifier, coil.hostnameVerifier)

        val wasabiLeaf = fakeWasabiCert()
        val fakeSession = sslSessionWithPeerCertificates(arrayOf(wasabiLeaf))

        // Multi-level bucket subdomain rejected by standard verifier on base client,
        // accepted ONLY on Coil's child client when leaf SAN matches *.s3.wasabisys.com.
        assertFalse(base.hostnameVerifier.verify("bucket.sub.s3.wasabisys.com", fakeSession))
        assertTrue(coil.hostnameVerifier.verify("bucket.sub.s3.wasabisys.com", fakeSession))

        // Overly broad non-S3 *.wasabisys.com SAN must be rejected on Coil's child client too.
        val broadSession = sslSessionWithPeerCertificates(arrayOf(fakeWasabiCert(san = "*.wasabisys.com")))
        assertFalse(coil.hostnameVerifier.verify("bucket.sub.s3.wasabisys.com", broadSession))

        // Non-Wasabi host delegates to default verifier on both clients.
        val expectedNonWasabi =
            HttpsURLConnection.getDefaultHostnameVerifier().verify("api.kiramanga.me", fakeSession)
        assertEquals(expectedNonWasabi, base.hostnameVerifier.verify("api.kiramanga.me", fakeSession))
        assertEquals(expectedNonWasabi, coil.hostnameVerifier.verify("api.kiramanga.me", fakeSession))
    }

    private fun sslSessionWithPeerCertificates(certs: Array<Certificate>): SSLSession =
        Proxy.newProxyInstance(
            SSLSession::class.java.classLoader,
            arrayOf(SSLSession::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getPeerCertificates" -> certs
                "isValid" -> true
                else -> null
            }
        } as SSLSession

    @Suppress("TooManyFunctions")
    private fun fakeWasabiCert(san: String = "*.s3.wasabisys.com"): X509Certificate =
        object : X509Certificate() {
            override fun getSubjectAlternativeNames(): MutableCollection<MutableList<*>> {
                val entry: MutableList<*> = mutableListOf<Any>(2, san)
                return mutableListOf(entry)
            }

            override fun getSubjectX500Principal(): X500Principal = X500Principal("CN=*.s3.wasabisys.com")

            override fun getEncoded(): ByteArray = ByteArray(0)

            override fun verify(key: PublicKey?) = Unit

            override fun verify(
                key: PublicKey?,
                sigProvider: String?,
            ) = Unit

            override fun toString(): String = "FakeWasabiCert"

            override fun getPublicKey(): PublicKey = throw UnsupportedOperationException()

            override fun hasUnsupportedCriticalExtension(): Boolean = false

            override fun getCriticalExtensionOIDs(): MutableSet<String> = mutableSetOf()

            override fun getNonCriticalExtensionOIDs(): MutableSet<String> = mutableSetOf()

            override fun getExtensionValue(oid: String?): ByteArray? = null

            override fun checkValidity() = Unit

            override fun checkValidity(date: Date?) = Unit

            override fun getVersion(): Int = 3

            override fun getSerialNumber(): BigInteger = BigInteger.ONE

            @Deprecated("Deprecated in Java")
            override fun getIssuerDN(): Principal = subjectX500Principal

            @Deprecated("Deprecated in Java")
            override fun getSubjectDN(): Principal = subjectX500Principal

            override fun getNotBefore(): Date = Date(0)

            override fun getNotAfter(): Date = Date(Long.MAX_VALUE)

            override fun getTBSCertificate(): ByteArray = ByteArray(0)

            override fun getSignature(): ByteArray = ByteArray(0)

            override fun getSigAlgName(): String = "SHA256withRSA"

            override fun getSigAlgOID(): String = "1.2.840.113549.1.1.11"

            override fun getSigAlgParams(): ByteArray? = null

            override fun getIssuerUniqueID(): BooleanArray? = null

            override fun getSubjectUniqueID(): BooleanArray? = null

            override fun getKeyUsage(): BooleanArray? = null

            override fun getBasicConstraints(): Int = -1
        }
}
