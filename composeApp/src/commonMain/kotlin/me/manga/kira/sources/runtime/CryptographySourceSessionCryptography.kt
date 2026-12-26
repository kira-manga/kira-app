package me.manga.kira.sources.runtime

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.DelicateCryptographyApi
import dev.whyoleg.cryptography.algorithms.ChaCha20Poly1305
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDH
import dev.whyoleg.cryptography.algorithms.HMAC
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.algorithms.SHA384
import me.manga.kira.sources.contracts.SourceP256Session
import me.manga.kira.sources.contracts.SourceSessionCryptography
import kotlin.concurrent.Volatile

/**
 * Multiplatform [SourceSessionCryptography] backed by `dev.whyoleg.cryptography`
 * (`CryptographyProvider.Default` — JDK/BouncyCastle on Android/Desktop and CryptoKit on iOS).
 */
class CryptographySourceSessionCryptography(
    private val provider: CryptographyProvider = CryptographyProvider.Default,
) : SourceSessionCryptography {
    override suspend fun createP256Session(): SourceP256Session {
        val ecdh = provider.get(ECDH)
        val keyPair = ecdh.keyPairGenerator(EC.Curve.P256).generateKey()
        val encodedPublicKey = keyPair.publicKey.encodeToByteArray(EC.PublicKey.Format.RAW)
        require(
            encodedPublicKey.size == P256_UNCOMPRESSED_POINT_BYTES &&
                encodedPublicKey[0] == SEC1_UNCOMPRESSED_TAG,
        ) {
            "Unexpected P-256 public key encoding"
        }
        return EphemeralP256Session(
            ecdh = ecdh,
            rawPublicKey = encodedPublicKey,
            initialPrivateKey = keyPair.privateKey,
        )
    }

    override suspend fun sha256(input: ByteArray): ByteArray = provider.get(SHA256).hasher().hash(input)

    override suspend fun sha384(input: ByteArray): ByteArray = provider.get(SHA384).hasher().hash(input)

    override suspend fun hmacSha384(
        key: ByteArray,
        input: ByteArray,
    ): ByteArray {
        val hmacKey = provider.get(HMAC).keyDecoder(SHA384).decodeFromByteArray(HMAC.Key.Format.RAW, key)
        return hmacKey.signatureGenerator().generateSignature(input)
    }

    @OptIn(DelicateCryptographyApi::class)
    override suspend fun decryptChaCha20Poly1305(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextAndTag: ByteArray,
        associatedData: ByteArray,
    ): ByteArray {
        require(key.size == CHACHA20_KEY_BYTES) { "ChaCha20-Poly1305 requires a 32-byte key" }
        require(nonce.size == CHACHA20_NONCE_BYTES) { "ChaCha20-Poly1305 requires a 12-byte nonce" }
        require(ciphertextAndTag.size >= CHACHA20_TAG_BYTES) { "ChaCha20-Poly1305 ciphertext must include 16-byte tag" }
        val secretKey =
            provider.get(ChaCha20Poly1305).keyDecoder().decodeFromByteArray(ChaCha20Poly1305.Key.Format.RAW, key)
        return secretKey.cipher().decryptWithIv(
            iv = nonce,
            ciphertext = ciphertextAndTag,
            associatedData = associatedData,
        )
    }

    private class EphemeralP256Session(
        private val ecdh: ECDH,
        private val rawPublicKey: ByteArray,
        initialPrivateKey: ECDH.PrivateKey,
    ) : SourceP256Session {
        @Volatile
        private var privateKey: ECDH.PrivateKey? = initialPrivateKey

        override val publicKey: ByteArray
            get() = rawPublicKey.copyOf()

        override suspend fun sharedSecret(peerPublicKey: ByteArray): ByteArray {
            val activeKey = checkNotNull(privateKey) { "P-256 session has been closed" }
            require(
                peerPublicKey.size == P256_UNCOMPRESSED_POINT_BYTES &&
                    peerPublicKey[0] == SEC1_UNCOMPRESSED_TAG,
            ) {
                "Peer P-256 public key must be a 65-byte uncompressed SEC1 point"
            }
            val peer = ecdh.publicKeyDecoder(EC.Curve.P256).decodeFromByteArray(EC.PublicKey.Format.RAW, peerPublicKey)
            return activeKey.sharedSecretGenerator().generateSharedSecretToByteArray(peer)
        }

        override fun close() {
            privateKey = null
        }
    }

    private companion object {
        const val P256_UNCOMPRESSED_POINT_BYTES = 65
        const val SEC1_UNCOMPRESSED_TAG: Byte = 4
        const val CHACHA20_KEY_BYTES = 32
        const val CHACHA20_NONCE_BYTES = 12
        const val CHACHA20_TAG_BYTES = 16
    }
}
