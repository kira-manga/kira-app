package me.manga.kira.sources.runtime

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.cache.HttpCache
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.reader.Page
import me.manga.kira.sources.contracts.SourceRequest
import me.manga.kira.sources.engine.GenericSourceClient
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull

@Suppress("MagicNumber")
class DilarEciesV16RuntimeTest {
    private val crypto = CryptographySourceSessionCryptography()

    @Test
    fun p256EcdhAndPrimitivesAgreeAndRejectTampering() =
        runTest {
            val alice = crypto.createP256Session()
            val bob = crypto.createP256Session()
            try {
                assertEquals(65, alice.publicKey.size)
                assertEquals(4.toByte(), alice.publicKey[0])
                val secretA = alice.sharedSecret(bob.publicKey)
                val secretB = bob.sharedSecret(alice.publicKey)
                assertEquals(32, secretA.size)
                assertContentEquals(secretA, secretB)

                val invalidPoint = ByteArray(65).also { it[0] = 4 }
                assertFailsWith<Throwable> { alice.sharedSecret(invalidPoint) }
            } finally {
                alice.close()
                bob.close()
            }

            assertFailsWith<IllegalStateException> { alice.sharedSecret(bob.publicKey) }
            assertEquals(32, crypto.sha256("kira".encodeToByteArray()).size)
            assertEquals(48, crypto.sha384("kira".encodeToByteArray()).size)
            assertEquals(48, crypto.hmacSha384("key".encodeToByteArray(), "msg".encodeToByteArray()).size)
        }

    @Test
    fun sensitiveExecutorRejectsDisallowedPluginsAndEnforcesByteLimit() =
        runTest {
            val mockEngine = MockEngine { respond("ok") }
            assertFailsWith<IllegalArgumentException> {
                KtorSensitiveHttpExecutor(HttpClient(mockEngine) { install(HttpCache) })
            }
            assertFailsWith<IllegalArgumentException> {
                KtorSensitiveHttpExecutor(HttpClient(mockEngine) { install(HttpRedirect) })
            }
            assertFailsWith<IllegalArgumentException> {
                KtorSensitiveHttpExecutor(HttpClient(mockEngine) { install(HttpCookies) })
            }

            val oversizedEngine =
                MockEngine {
                    respond(
                        content = "0123456789abcdef",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            val executor = KtorSensitiveHttpExecutor(HttpClient(oversizedEngine) { followRedirects = false })
            val ok = executor.execute(SourceRequest("https://dilar.tube/api/chapters/42"), maxResponseBytes = 16)
            assertEquals("0123456789abcdef", ok.body)
            assertFailsWith<SerializationException> {
                executor.execute(SourceRequest("https://dilar.tube/api/chapters/42"), maxResponseBytes = 15)
            }
        }

    @Test
    fun genericSourceClientDecryptsDilarEciesV16PagesEndToEnd() =
        runTest {
            val seenDhHeaders = mutableListOf<String>()
            val sensitiveClient =
                HttpClient(
                    MockEngine { request ->
                        assertEquals("https://dilar.tube/api/chapters/42", request.url.toString())
                        assertEquals("16", request.headers["X-Crypto-Caps"])
                        val clientPubB64 = assertNotNull(request.headers["X-DH-Pub"])
                        seenDhHeaders += clientPubB64
                        val envelope =
                            DilarEciesV16TestFixture.encryptEnvelope(
                                crypto = crypto,
                                clientPoint = DilarEciesV16TestFixture.decodeBase64Url(clientPubB64),
                                plaintext = DilarEciesV16TestFixture.payload,
                            )
                        respond(
                            content = envelope,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    },
                ) { followRedirects = false }

            val client =
                GenericSourceClient(
                    config = DilarEciesV16TestFixture.config(),
                    http = DilarEciesV16TestFixture.failingHttp(),
                    headerStore = DilarEciesV16TestFixture.emptyHeaders(),
                    sensitiveHttp = KtorSensitiveHttpExecutor(sensitiveClient),
                    sessionCryptography = crypto,
                )

            val result = client.pages(DilarEciesV16TestFixture.manga(), DilarEciesV16TestFixture.chapter()).first()
            val pages = assertIs<AppResult.Success<List<Page>>>(result).value
            assertEquals(
                listOf(
                    "https://dilar.tube/uploads/releases/123/fixture/hq/001.webp?t=tok123",
                    "https://dilar.tube/uploads/releases/123/fixture/hq/002.webp?t=tok123",
                ),
                pages.map { it.url },
            )
            assertEquals(1, seenDhHeaders.size)
            sensitiveClient.close()
        }
}
