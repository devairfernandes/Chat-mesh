package com.chatmesh.core.crypto

import com.chatmesh.core.model.DeviceIdentity
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * ADAPTADOR PLACEHOLDER PARA PROTÓTIPO DO MVP — NÃO FORNECE SEGURANÇA REAL.
 *
 * Objetivo:
 * - Permitir navegar pelas telas de cadastro, conversas e chat 1:1 no Android sem
 *   inventar criptografia própria insegura.
 * - Isolar o ponto exato de substituição por uma biblioteca reconhecida
 *   (ex.: Signal Protocol / libsignal-android).
 *
 * NÃO use esta classe em produção.
 */
class PlaceholderCryptoEngine : CryptoEngine {

    private val encoder = Base64.getEncoder()
    private val decoder = Base64.getDecoder()
    private val secureRandom = SecureRandom()

    override fun createDeviceIdentity(
        userId: String,
        deviceId: String,
        displayName: String,
        handle: String
    ): DeviceIdentity {
        val randomBytes = ByteArray(32).also { secureRandom.nextBytes(it) }
        val publicKeyBase64 = encoder.encodeToString(randomBytes)
        val fingerprint = sha256ShortFingerprint(randomBytes)

        return DeviceIdentity(
            userId = userId,
            deviceId = deviceId,
            displayName = displayName,
            handle = handle,
            publicKeyBase64 = publicKeyBase64,
            publicKeyFingerprint = fingerprint,
            createdAtMillis = System.currentTimeMillis()
        )
    }

    override fun exportPublicKeyBundle(identity: DeviceIdentity): KeyBundle {
        return KeyBundle(
            userId = identity.userId,
            deviceId = identity.deviceId,
            identityPublicKeyBase64 = identity.publicKeyBase64,
            signedPreKeyBase64 = "PLACEHOLDER_SIGNED_PREKEY",
            signatureBase64 = "PLACEHOLDER_SIGNATURE",
            oneTimePreKeyBase64 = null
        )
    }

    override fun encrypt(
        senderIdentity: DeviceIdentity,
        recipientPublicKeyBase64: String,
        plaintext: String
    ): EncryptedPayload {
        // Apenas encapsula em Base64 com prefixo explícito de protótipo.
        // Substituir por Signal SessionCipher.encrypt() na integração real.
        val envelopeTag = "DEMO_E2EE_PLACEHOLDER:"
        val raw = (envelopeTag + plaintext).toByteArray(StandardCharsets.UTF_8)
        return EncryptedPayload(
            protocolVersion = PROTOCOL_VERSION_PLACEHOLDER,
            ciphertextBase64 = encoder.encodeToString(raw)
        )
    }

    override fun decrypt(
        recipientIdentity: DeviceIdentity,
        senderPublicKeyBase64: String,
        payload: EncryptedPayload
    ): String {
        val decoded = String(decoder.decode(payload.ciphertextBase64), StandardCharsets.UTF_8)
        val envelopeTag = "DEMO_E2EE_PLACEHOLDER:"
        if (!decoded.startsWith(envelopeTag)) {
            throw CryptoException("Payload inválido ou incompatível com o adaptador de protótipo.")
        }
        return decoded.removePrefix(envelopeTag)
    }

    private fun sha256ShortFingerprint(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.take(8)
            .joinToString(":") { "%02X".format(it) }
    }

    companion object {
        const val PROTOCOL_VERSION_PLACEHOLDER = 0
    }
}
