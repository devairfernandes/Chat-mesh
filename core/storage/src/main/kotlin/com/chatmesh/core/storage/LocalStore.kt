package com.chatmesh.core.storage

import com.chatmesh.core.model.Conversation
import com.chatmesh.core.model.DeviceIdentity
import com.chatmesh.core.model.EncryptedEnvelope
import com.chatmesh.core.model.MeshSettings
import com.chatmesh.core.model.Message
import com.chatmesh.core.model.MessageStatus
import kotlinx.coroutines.flow.Flow

/**
 * Contrato de persistência local do aparelho e fila de envio offline.
 * Em produção, implemente com Room (+ SQLCipher) para conversas/mensagens/fila
 * e DataStore/Keystore para identidade e preferências.
 */
interface LocalStore {
    val deviceIdentity: Flow<DeviceIdentity?>
    val conversations: Flow<List<Conversation>>
    val settings: Flow<MeshSettings>

    fun observeMessages(conversationId: String): Flow<List<Message>>

    suspend fun saveDeviceIdentity(identity: DeviceIdentity)
    suspend fun clearDeviceIdentity()

    suspend fun upsertConversation(conversation: Conversation)
    suspend fun saveMessage(message: Message)
    suspend fun updateMessageStatus(messageId: String, status: MessageStatus)

    suspend fun enqueueOutgoing(envelope: EncryptedEnvelope)
    suspend fun getOutgoingQueue(): List<EncryptedEnvelope>
    suspend fun removeFromOutgoingQueue(envelopeId: String)

    suspend fun updateSettings(transform: (MeshSettings) -> MeshSettings)
}
