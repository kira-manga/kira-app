package me.manga.kira.sources.runtime

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.DelicateCryptographyApi
import dev.whyoleg.cryptography.algorithms.ChaCha20Poly1305
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.sources.contracts.HeaderStore
import me.manga.kira.sources.contracts.HttpExecutor
import me.manga.kira.sources.contracts.SourceRequest
import me.manga.kira.sources.contracts.SourceResponse
import me.manga.kira.sources.contracts.model.EndpointSpec
import me.manga.kira.sources.contracts.model.FieldSpec
import me.manga.kira.sources.contracts.model.SourceConfig
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@Suppress("MagicNumber")
internal object DilarEciesV16TestFixture {
    private const val DILAR_V16_LABEL = "dilar.response.ecies.v16"

    val payload: String =
        """
        {
          "id": "42",
          "series_id": "7",
          "storage_key": "123/fixture",
          "media_token": "tok123",
          "pages": [{"url": "001.webp"}, {"url": "002.webp"}],
          "webp_pages": []
        }
        """.trimIndent()

    fun config(): SourceConfig =
        SourceConfig(
            api = "Dilar",
            language = "(AR)",
            baseUrl = "https://dilar.tube",
            engine = "generic",
            usesCapturedHeaders = false,
            headers = emptyMap(),
            endpoints =
                mapOf(
                    "home" to EndpointSpec(url = "{baseUrl}/api/mangas?page={page}", format = "json", root = "data"),
                    "details" to EndpointSpec(url = "{baseUrl}/api/mangas/{id}", format = "json"),
                    "pages" to
                        EndpointSpec(
                            url = "{baseUrl}/api/chapters/{chapterId}",
                            format = "dilar-ecies-v16",
                            root = "pages",
                        ),
                ),
            fields =
                mapOf(
                    "item.title" to FieldSpec(path = "title"),
                    "item.url" to FieldSpec(path = "url"),
                    "detail.title" to FieldSpec(path = "title"),
                    "chapter.number" to FieldSpec(path = "chapter"),
                    "chapter.url" to FieldSpec(path = "url"),
                    "page.image" to FieldSpec(path = "url"),
                    "page.order" to FieldSpec(path = "order"),
                ),
        )

    fun manga(): Manga =
        Manga(
            api = "Dilar",
            language = "(AR)",
            title = "Fixture Manga",
            url = "https://dilar.tube/api/mangas/7",
            coverUrl = "https://dilar.tube/cover.webp",
            rating = null,
            genres = emptyList(),
        )

    fun chapter(): Chapter =
        Chapter(
            number = "1",
            name = "Chapter 1",
            url = "https://dilar.tube/r/42",
            date = null,
            isDownloaded = false,
            isBookmarked = false,
        )

    fun failingHttp(): HttpExecutor =
        object : HttpExecutor {
            override suspend fun execute(request: SourceRequest): SourceResponse =
                error("regular http must not be called for dilar-ecies-v16")
        }

    fun emptyHeaders(): HeaderStore =
        object : HeaderStore {
            override suspend fun headersFor(api: String): Map<String, String> = emptyMap()

            override suspend fun save(
                api: String,
                headers: Map<String, String>,
            ) = Unit
        }

    @OptIn(ExperimentalEncodingApi::class)
    fun decodeBase64Url(value: String): ByteArray {
        val padded = value + "=".repeat((4 - value.length % 4) % 4)
        return Base64.UrlSafe.decode(padded)
    }

    @OptIn(ExperimentalEncodingApi::class, DelicateCryptographyApi::class)
    suspend fun encryptEnvelope(
        crypto: CryptographySourceSessionCryptography,
        clientPoint: ByteArray,
        plaintext: String,
    ): String {
        val server = crypto.createP256Session()
        try {
            val serverPoint = server.publicKey
            val epoch = 1_729_000_000L
            val iv = ByteArray(16) { (it + 1).toByte() }
            val shared = server.sharedSecret(clientPoint)
            val lp = { b: ByteArray -> byteArrayOf((b.size ushr 8).toByte(), b.size.toByte()) + b }
            val b64 = { b: ByteArray -> Base64.UrlSafe.encode(b).trimEnd('=') }
            val salt = crypto.hmacSha384(clientPoint + iv, lp(serverPoint))
            val suffix = b64(crypto.sha384(lp(iv) + lp(serverPoint))).take(22)
            val info = "$DILAR_V16_LABEL|$epoch|$suffix".encodeToByteArray()
            val prk = crypto.hmacSha384(salt, shared)
            val first = crypto.hmacSha384(prk, info + byteArrayOf(1))
            val second = crypto.hmacSha384(prk, first + info + byteArrayOf(2))
            val key = first.copyOfRange(0, 32)
            val nonce = ByteArray(24)
            first.copyInto(nonce, destinationOffset = 0, startIndex = 32, endIndex = 48)
            second.copyInto(nonce, destinationOffset = 16, startIndex = 0, endIndex = 8)
            val subkey = hChaCha20Derive(key, nonce.copyOfRange(0, 16))
            val ietfNonce =
                ByteArray(12).also { out ->
                    nonce.copyInto(out, destinationOffset = 4, startIndex = 16, endIndex = 24)
                }
            val plainBytes = plaintext.encodeToByteArray()
            val u32Len = ByteArray(4) { (plainBytes.size ushr ((3 - it) * 8)).toByte() }
            val aad =
                crypto.sha256(
                    lp(DILAR_V16_LABEL.encodeToByteArray()) +
                        lp("16".encodeToByteArray()) +
                        lp(epoch.toString().encodeToByteArray()) +
                        lp(serverPoint) +
                        lp(iv) +
                        lp(u32Len),
                )
            val cipherKey =
                CryptographyProvider.Default
                    .get(ChaCha20Poly1305)
                    .keyDecoder()
                    .decodeFromByteArray(ChaCha20Poly1305.Key.Format.RAW, subkey)
            val ctAndTag = cipherKey.cipher().encryptWithIv(ietfNonce, plainBytes, aad)
            val ct = ctAndTag.copyOfRange(0, ctAndTag.size - 16)
            val tag = ctAndTag.copyOfRange(ctAndTag.size - 16, ctAndTag.size)
            return JsonObject(
                mapOf(
                    "v" to JsonPrimitive(16),
                    "e" to JsonPrimitive(epoch),
                    "epk" to JsonPrimitive(b64(serverPoint)),
                    "iv" to JsonPrimitive(b64(iv)),
                    "ct" to JsonPrimitive(b64(ct)),
                    "tag" to JsonPrimitive(b64(tag)),
                ),
            ).toString()
        } finally {
            server.close()
        }
    }

    private fun hChaCha20Derive(
        key: ByteArray,
        nonce: ByteArray,
    ): ByteArray {
        val state = IntArray(16)
        state[0] = 0x61707865
        state[1] = 0x3320646e
        state[2] = 0x79622d32
        state[3] = 0x6b206574
        repeat(8) { idx ->
            val offset = idx * 4
            state[4 + idx] =
                (key[offset].toInt() and 0xFF) or
                ((key[offset + 1].toInt() and 0xFF) shl 8) or
                ((key[offset + 2].toInt() and 0xFF) shl 16) or
                ((key[offset + 3].toInt() and 0xFF) shl 24)
        }
        repeat(4) { idx ->
            val offset = idx * 4
            state[12 + idx] =
                (nonce[offset].toInt() and 0xFF) or
                ((nonce[offset + 1].toInt() and 0xFF) shl 8) or
                ((nonce[offset + 2].toInt() and 0xFF) shl 16) or
                ((nonce[offset + 3].toInt() and 0xFF) shl 24)
        }
        repeat(10) {
            quarter(state, 0, 4, 8, 12)
            quarter(state, 1, 5, 9, 13)
            quarter(state, 2, 6, 10, 14)
            quarter(state, 3, 7, 11, 15)
            quarter(state, 0, 5, 10, 15)
            quarter(state, 1, 6, 11, 12)
            quarter(state, 2, 7, 8, 13)
            quarter(state, 3, 4, 9, 14)
        }
        return ByteArray(32).also { out ->
            for (i in 0 until 8) {
                val word = state[if (i < 4) i else i + 8]
                repeat(4) { out[i * 4 + it] = (word ushr (it * 8)).toByte() }
            }
        }
    }

    private fun quarter(
        s: IntArray,
        a: Int,
        b: Int,
        c: Int,
        d: Int,
    ) {
        fun rotl(
            v: Int,
            bits: Int,
        ): Int = (v shl bits) or (v ushr (32 - bits))
        s[a] += s[b]
        s[d] = rotl(s[d] xor s[a], 16)
        s[c] += s[d]
        s[b] = rotl(s[b] xor s[c], 12)
        s[a] += s[b]
        s[d] = rotl(s[d] xor s[a], 8)
        s[c] += s[d]
        s[b] = rotl(s[b] xor s[c], 7)
    }
}
