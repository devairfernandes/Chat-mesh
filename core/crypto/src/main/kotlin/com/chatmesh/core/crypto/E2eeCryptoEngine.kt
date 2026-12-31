package com.chatmesh.core.crypto

import com.chatmesh.core.model.DeviceIdentity
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Implementação real de criptografia ponta a ponta (E2EE) usando apenas primitivas
 * padronizadas e auditadas do JCA/BoringSSL (Android API 26+ e JVM 21):
 *
 * - Acordo de chaves: ECDH na curva secp256r1 (P-256)
 * - Derivação de chave: HKDF-SHA256 (RFC 5869)
 * - Cifragem autenticada: AES-256-GCM (IV aleatório de 96 bits, tag de 128 bits)
 * - Assinatura de autenticação no relay: ECDSA (SHA256withECDSA)
 *
 * Formato de ciphertextBase64 (v1): Base64(iv[12] || ciphertext_with_gcm_tag)
 */
class E2eeCryptoEngine : CryptoEngine {

    private val encoder = Base64.getEncoder()
    private val decoder = Base64.getDecoder()
    private val secureRandom = SecureRandom()
    private val keyFactory = KeyFactory.getInstance("EC")

    private val privateKeysByUserId = mutableMapOf<String, PrivateKey>()

    override fun createDeviceIdentity(
        userId: String,
        deviceId: String,
        displayName: String,
        handle: String
    ): DeviceIdentity {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        val keyPair: KeyPair = kpg.generateKeyPair()

        privateKeysByUserId[userId] = keyPair.private
        val pubDer = keyPair.public.encoded
        return DeviceIdentity(
            userId = userId,
            deviceId = deviceId,
            displayName = displayName,
            handle = handle,
            publicKeyBase64 = encoder.encodeToString(pubDer),
            publicKeyFingerprint = sha256ShortFingerprint(pubDer),
            createdAtMillis = System.currentTimeMillis()
        )
    }

    /**
     * Carrega uma chave privada PKCS#8 (Base64) já salva localmente no dispositivo.
     */
    fun importPrivateKey(userId: String, privateKeyPkcs8Base64: String) {
        val pkBytes = decoder.decode(privateKeyPkcs8Base64)
        val privateKey = keyFactory.generatePrivate(PKCS8EncodedKeySpec(pkBytes))
        privateKeysByUserId[userId] = privateKey
    }

    /**
     * Exporta a chave privada em PKCS#8 Base64 para persistência local protegida.
     * Nunca deve ser enviada ao servidor.
     */
    fun exportPrivateKeyPkcs8Base64(userId: String): String {
        val pk = privateKeysByUserId[userId]
            ?: throw CryptoException("Chave privada não carregada para $userId")
        return encoder.encodeToString(pk.encoded)
    }

    override fun exportPublicKeyBundle(identity: DeviceIdentity): KeyBundle {
        val signature = signUtf8(identity.userId, identity.publicKeyBase64)
        return KeyBundle(
            userId = identity.userId,
            deviceId = identity.deviceId,
            identityPublicKeyBase64 = identity.publicKeyBase64,
            signedPreKeyBase64 = identity.publicKeyBase64,
            signatureBase64 = signature,
            oneTimePreKeyBase64 = null
        )
    }

    override fun encrypt(
        senderIdentity: DeviceIdentity,
        recipientPublicKeyBase64: String,
        plaintext: String
    ): EncryptedPayload {
        if (recipientPublicKeyBase64.isBlank()) {
            throw CryptoException("Chave pública do destinatário ausente.")
        }
        val senderPrivate = privateKeysByUserId[senderIdentity.userId]
            ?: throw CryptoException("Chave privada do remetente não carregada.")
        val recipientPublic = decodePublicKey(recipientPublicKeyBase64)

        val aesKey = deriveAesKey(senderPrivate, recipientPublic)
        val iv = ByteArray(GCM_IV_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))

        val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)

        return EncryptedPayload(
            protocolVersion = PROTOCOL_VERSION_E2EE_V1,
            ciphertextBase64 = encoder.encodeToString(combined)
        )
    }

    override fun decrypt(
        recipientIdentity: DeviceIdentity,
        senderPublicKeyBase64: String,
        payload: EncryptedPayload
    ): String {
        if (payload.protocolVersion != PROTOCOL_VERSION_E2EE_V1) {
            throw CryptoException("Versão de protocolo não suportada: ${payload.protocolVersion}")
        }
        if (senderPublicKeyBase64.isBlank()) {
            throw CryptoException("Chave pública do remetente ausente.")
        }
        val recipientPrivate = privateKeysByUserId[recipientIdentity.userId]
            ?: throw CryptoException("Chave privada do destinatário não carregada.")
        val senderPublic = decodePublicKey(senderPublicKeyBase64)

        val combined = decoder.decode(payload.ciphertextBase64)
        if (combined.size <= GCM_IV_LENGTH_BYTES) {
            throw CryptoException("Ciphertext truncado ou inválido.")
        }
        val iv = combined.copyOfRange(0, GCM_IV_LENGTH_BYTES)
        val ciphertext = combined.copyOfRange(GCM_IV_LENGTH_BYTES, combined.size)

        val aesKey = deriveAesKey(recipientPrivate, senderPublic)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        } catch (ex: Exception) {
            throw CryptoException("Falha na autenticação/decifragem AEAD.", ex)
        }
    }

    /**
     * Assina uma string UTF-8 com ECDSA (SHA256withECDSA) em formato DER Base64,
     * compatível diretamente com `crypto.verify('sha256', ...)` no Node.js.
     */
    fun signUtf8(userId: String, message: String): String {
        val privateKey = privateKeysByUserId[userId]
            ?: throw CryptoException("Chave privada não carregada para assinatura ($userId)")
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey, secureRandom)
        sig.update(message.toByteArray(StandardCharsets.UTF_8))
        return encoder.encodeToString(sig.sign())
    }

    /**
     * Calcula o texto canônico assinado nas requisições autenticadas ao relay:
     * METHOD\nPATH\nTIMESTAMP_MS\nSHA256_HEX_BODY
     */
    fun signRelayRequest(
        userId: String,
        method: String,
        pathWithoutQuery: String,
        timestampMillis: Long,
        bodyUtf8: String
    ): String {
        val bodyHashHex = sha256Hex(bodyUtf8.toByteArray(StandardCharsets.UTF_8))
        val canonical = "${method.uppercase()}\n$pathWithoutQuery\n$timestampMillis\n$bodyHashHex"
        return signUtf8(userId, canonical)
    }

    private fun decodePublicKey(publicKeyBase64: String): PublicKey =
        try {
            val bytes = decoder.decode(publicKeyBase64)
            keyFactory.generatePublic(X509EncodedKeySpec(bytes))
        } catch (ex: Exception) {
            throw CryptoException("Chave pública EC inválida.", ex)
        }

    private fun deriveAesKey(privateKey: PrivateKey, peerPublicKey: PublicKey): SecretKeySpec {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(privateKey)
        ka.doPhase(peerPublicKey, true)
        val sharedSecret = ka.generateSecret()
        val keyBytes = hkdfSha256(
            ikm = sharedSecret,
            salt = HKDF_SALT,
            info = HKDF_INFO,
            length = 32
        )
        return SecretKeySpec(keyBytes, "AES")
    }

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)

        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val output = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            mac.reset()
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val copyLen = minOf(t.size, length - offset)
            System.arraycopy(t, 0, output, offset, copyLen)
            offset += copyLen
            counter++
        }
        return output
    }

    private fun sha256ShortFingerprint(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.take(8).joinToString(":") { "%02X".format(it) }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    companion object {
        const val PROTOCOL_VERSION_E2EE_V1 = 1
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128
        private val HKDF_SALT = "ChatMesh-E2EE-v1-Salt".toByteArray(StandardCharsets.UTF_8)
        private val HKDF_INFO = "ChatMesh-AES-256-GCM-Key".toByteArray(StandardCharsets.UTF_8)
    }
}
