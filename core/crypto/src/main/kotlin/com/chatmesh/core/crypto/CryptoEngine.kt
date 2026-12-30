package com.chatmesh.core.crypto

import com.chatmesh.core.model.DeviceIdentity

/**
 * Pacote público de chaves publicado no backend/accounts para estabelecimento de sessão E2EE.
 * Equivalente conceitual a um PreKeyBundle do protocolo Signal.
 */
data class KeyBundle(
    val userId: String,
    val deviceId: String,
    val identityPublicKeyBase64: String,
    val signedPreKeyBase64: String,
    val signatureBase64: String,
    val oneTimePreKeyBase64: String? = null
)

/**
 * Payload opaco produzido por uma implementação real de E2EE.
 */
data class EncryptedPayload(
    val protocolVersion: Int,
    val ciphertextBase64: String
)

class CryptoException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Contrato de criptografia ponta a ponta (E2EE) do ChatMesh.
 *
 * IMPORTANTE: Não implemente criptografia "do zero".
 * Em produção, forneça uma implementação baseada em biblioteca auditada,
 * como Signal Protocol (libsignal-android), MLS ou Google Tink (para envelopes/storage).
 */
interface CryptoEngine {
    /**
     * Gera ou recupera a identidade local do dispositivo.
     * As chaves privadas devem permanecer no Android Keystore / armazenamento protegido.
     */
    fun createDeviceIdentity(
        userId: String,
        deviceId: String,
        displayName: String,
        handle: String
    ): DeviceIdentity

    /**
     * Retorna o bundle público para registro no servidor de contas.
     */
    fun exportPublicKeyBundle(identity: DeviceIdentity): KeyBundle

    /**
     * Cifra o texto plano localmente antes de enviar ao relay ou fila offline.
     */
    fun encrypt(
        senderIdentity: DeviceIdentity,
        recipientPublicKeyBase64: String,
        plaintext: String
    ): EncryptedPayload

    /**
     * Decifra um payload recebido localmente no dispositivo do destinatário.
     */
    fun decrypt(
        recipientIdentity: DeviceIdentity,
        senderPublicKeyBase64: String,
        payload: EncryptedPayload
    ): String
}
