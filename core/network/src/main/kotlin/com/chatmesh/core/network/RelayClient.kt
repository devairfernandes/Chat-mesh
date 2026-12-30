package com.chatmesh.core.network

import com.chatmesh.core.crypto.KeyBundle
import com.chatmesh.core.model.EncryptedEnvelope
import com.chatmesh.core.model.User

/**
 * Cliente do servidor de contas e entrega temporária (relay).
 *
 * Princípio de privacidade:
 * O servidor apenas armazena e entrega [EncryptedEnvelope] opacos enquanto o destinatário
 * estiver offline, removendo-os após confirmação de entrega ou expiração (TTL).
 */
interface RelayClient {
    suspend fun registerAccount(user: User, keyBundle: KeyBundle): Result<Unit>
    suspend fun fetchPublicKeyBundle(userId: String): Result<KeyBundle?>
    suspend fun sendEnvelope(envelope: EncryptedEnvelope): Result<Unit>
    suspend fun fetchPendingEnvelopes(recipientUserId: String): Result<List<EncryptedEnvelope>>
    suspend fun acknowledgeDelivered(envelopeIds: List<String>): Result<Unit>
}
