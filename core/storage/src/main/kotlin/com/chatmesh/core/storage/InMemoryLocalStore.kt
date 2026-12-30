package com.chatmesh.core.storage

import com.chatmesh.core.model.Conversation
import com.chatmesh.core.model.DeviceIdentity
import com.chatmesh.core.model.EncryptedEnvelope
import com.chatmesh.core.model.MeshSettings
import com.chatmesh.core.model.Message
import com.chatmesh.core.model.MessageStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Implementação em memória reativa (StateFlow) para o protótipo inicial do MVP.
 * Mantém a interface desacoplada para futura troca por Room + SQLCipher + DataStore.
 */
class InMemoryLocalStore : LocalStore {

    private val queueMutex = Mutex()
    private val outgoingQueue = mutableListOf<EncryptedEnvelope>()

    private val _deviceIdentity = MutableStateFlow<DeviceIdentity?>(null)
    override val deviceIdentity: Flow<DeviceIdentity?> = _deviceIdentity.asStateFlow()

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: Flow<List<Conversation>> = _conversations.asStateFlow()

    private val _messagesByConversation = MutableStateFlow<Map<String, List<Message>>>(emptyMap())

    private val _settings = MutableStateFlow(MeshSettings())
    override val settings: Flow<MeshSettings> = _settings.asStateFlow()

    override fun observeMessages(conversationId: String): Flow<List<Message>> =
        _messagesByConversation.map { map ->
            map[conversationId].orEmpty().sortedBy { it.timestampMillis }
        }

    override suspend fun saveDeviceIdentity(identity: DeviceIdentity) {
        _deviceIdentity.value = identity
    }

    override suspend fun clearDeviceIdentity() {
        _deviceIdentity.value = null
    }

    override suspend fun upsertConversation(conversation: Conversation) {
        _conversations.update { current ->
            val filtered = current.filterNot { it.id == conversation.id }
            (filtered + conversation).sortedByDescending { it.lastMessageTimestampMillis }
        }
    }

    override suspend fun saveMessage(message: Message) {
        _messagesByConversation.update { current ->
            val existing = current[message.conversationId].orEmpty().filterNot { it.id == message.id }
            current + (message.conversationId to (existing + message))
        }
        _conversations.update { list ->
            list.map { convo ->
                if (convo.id == message.conversationId) {
                    convo.copy(
                        lastMessagePreview = message.body,
                        lastMessageTimestampMillis = message.timestampMillis,
                        unreadCount = if (message.isFromMe) 0 else convo.unreadCount + 1
                    )
                } else {
                    convo
                }
            }.sortedByDescending { it.lastMessageTimestampMillis }
        }
    }

    override suspend fun updateMessageStatus(messageId: String, status: MessageStatus) {
        _messagesByConversation.update { current ->
            current.mapValues { (_, messages) ->
                messages.map { msg ->
                    if (msg.id == messageId) msg.copy(status = status) else msg
                }
            }
        }
    }

    override suspend fun enqueueOutgoing(envelope: EncryptedEnvelope) =
        queueMutex.withLock {
            outgoingQueue.add(envelope)
            Unit
        }

    override suspend fun getOutgoingQueue(): List<EncryptedEnvelope> =
        queueMutex.withLock { outgoingQueue.toList() }

    override suspend fun removeFromOutgoingQueue(envelopeId: String) =
        queueMutex.withLock {
            outgoingQueue.removeAll { it.envelopeId == envelopeId }
            Unit
        }

    override suspend fun updateSettings(transform: (MeshSettings) -> MeshSettings) {
        _settings.update(transform)
    }
}
