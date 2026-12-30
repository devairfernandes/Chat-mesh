package com.chatmesh.backend.delivery

/**
 * Contratos de referência para o servidor de entrega temporária (relay).
 *
 * Princípio store-and-forward cego:
 * - Aceita apenas envelopes cifrados opacos.
 * - Não tenta ler, indexar ou decifrar [ciphertextBase64].
 * - Remove o envelope após ACK do destinatário ou expiração ([expiresAtMillis]).
 */
data class RelayEnvelopeDto(
    val envelopeId: String,
    val conversationId: String,
    val senderDeviceId: String,
    val senderUserId: String,
    val recipientUserId: String,
    val protocolVersion: Int,
    val ciphertextBase64: String,
    val createdAtMillis: Long,
    val expiresAtMillis: Long
)

data class AcknowledgeRequest(
    val recipientUserId: String,
    val envelopeIds: List<String>
)

interface DeliveryRelayService {
    suspend fun enqueue(envelope: RelayEnvelopeDto)
    suspend fun fetchPending(recipientUserId: String, limit: Int = 100): List<RelayEnvelopeDto>
    suspend fun acknowledge(request: AcknowledgeRequest)
    suspend fun purgeExpired(nowMillis: Long): Int
}
